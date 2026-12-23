package io.github.lionelsy.zoteroreader.data.prefs

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.security.keystore.KeyPermanentlyInvalidatedException
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.domain.AppStrings
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.Key
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.KeyStoreSpi
import java.security.PrivateKey
import java.security.Provider
import java.security.ProviderException
import java.security.Security
import java.security.UnrecoverableKeyException
import java.security.cert.Certificate
import java.util.Collections
import java.util.Date
import java.util.Enumeration
import java.util.LinkedHashMap
import javax.crypto.KeyGenerator
import javax.crypto.spec.SecretKeySpec

/**
 * JVM behaviour of the legacy-container reader when the Keystore master-key lookup fails
 * transiently or the key under the legacy alias is permanently unusable: the reader must query
 * `getKey` directly without `containsAlias`, let transient Keystore errors propagate unwrapped so
 * [SecretInitRetry] retries them, keep genuinely permanent failures permanent, and (for the
 * migration-level case) leave the legacy container intact and park the launch in the
 * migration-pending fallback until a later launch can migrate.
 *
 * The new `(Context, Int)` reader constructor, the permanent subclass and the SDK-aware
 * classifier are resolved through [KeystoreFailureBridge] at run time, so these tests compile on
 * the baseline branch and fail with [AssertionError] until the implementation lands. No production
 * source text is read.
 */
class LegacyMigrationTransientKeyErrorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val provider = LegacyFakeKeyStoreProvider()

    @Before
    fun installFakeKeystore() {
        LegacyFakeKeyStoreSpi.reset()
        Security.removeProvider(provider.name)
        Security.addProvider(provider)
    }

    @After
    fun removeFakeKeystore() {
        Security.removeProvider(provider.name)
        LegacyFakeKeyStoreSpi.reset()
    }

    // ---------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------

    private fun ureFailure(message: String, cause: Throwable): UnrecoverableKeyException =
        UnrecoverableKeyException(message).also { it.initCause(cause) }

    private fun aesKey(): Key = SecretKeySpec(ByteArray(32), "AES")

    private fun legacyXmlFile(root: File): File =
        File(root, "shared_prefs/${AppPreferences.SECRET_PREFS_NAME}.xml")

    private fun writeLegacyXml(root: File): File {
        val file = legacyXmlFile(root)
        file.parentFile?.mkdirs()
        file.writeText(
            "<map>" +
                "<string name=\"__androidx_security_crypto_encrypted_prefs_key_keyset__\">" +
                "$LEGACY_KEYSET_HEX</string>" +
                "<string name=\"__androidx_security_crypto_encrypted_prefs_value_keyset__\">" +
                "$LEGACY_KEYSET_HEX</string>" +
                "</map>"
        )
        return file
    }

    private class FakeFilesContext(private val root: File) : ContextWrapper(null) {
        override fun getApplicationInfo(): ApplicationInfo {
            val info = ApplicationInfo()
            ApplicationInfo::class.java.getField("dataDir").set(info, root.absolutePath)
            return info
        }

        override fun getDataDir(): File = root

        override fun getApplicationContext(): Context = this

        override fun getPackageName(): String = "io.github.lionelsy.zoteroreader"
    }

    /** Minimal RSA key: a non-AES [Key] that `requireLegacyMasterKey` must reject. */
    private class FakeRsaPrivateKey : PrivateKey {
        override fun getAlgorithm(): String = "RSA"

        override fun getFormat(): String? = null

        override fun getEncoded(): ByteArray? = null
    }

    // ---------------------------------------------------------------------------------------
    // Reader-level cases (L1-L8)
    // ---------------------------------------------------------------------------------------

    @Test
    fun defaultJvmSdkZeroLegacyMissingKeyIsTransientUnavailable() {
        val root = tempFolder.newFolder("l1_default_sdk")
        val xml = writeLegacyXml(root)
        val before = xml.readBytes()
        val context = FakeFilesContext(root)
        val reader = AndroidLegacySecretContainerReader(context)

        assertTrue(
            "precondition: no scripted legacy key means getKey returns null",
            LegacyFakeKeyStoreSpi.keyByAlias.isEmpty()
        )

        val error = runCatching { reader.readKnownEntries() }.exceptionOrNull()

        assertNotNull("a missing legacy AES key must fail the read", error)
        val failure = error!!
        assertTrue(
            "a missing legacy key on JVM (sdk 0 <= 30) must surface as UnrecoverableKeyException: $failure",
            failure is UnrecoverableKeyException
        )
        assertFalse(
            "getKey == null on sdk <= 30 is transient, not the permanent subclass: $failure",
            KeystoreFailureBridge.isPermanentUnusableException(failure)
        )
        assertEquals(
            "getKey == null on sdk <= 30 must report the transient unavailable message: $failure",
            "Legacy secret master key is unavailable",
            failure.message
        )
        assertEquals(
            "the transient unavailable message must classify as possibly transient: $failure",
            SecretFailureKind.POSSIBLY_TRANSIENT,
            SecretFailureClassifier.classify(failure)
        )
        assertEquals(
            "requireLegacyMasterKey must query getKey directly without containsAlias",
            0,
            LegacyFakeKeyStoreSpi.containsAliasCalls
        )
        assertTrue(
            "requireLegacyMasterKey must call getKey",
            LegacyFakeKeyStoreSpi.getKeyCalls.isNotEmpty()
        )
        assertEquals("reading must not delete the legacy alias", 0, LegacyFakeKeyStoreSpi.deleteCalls)
        assertTrue("no legacy key alias may be created", LegacyFakeKeyStoreSpi.keyByAlias.isEmpty())
        assertArrayEquals("the legacy XML bytes must not change", before, xml.readBytes())
    }

    @Test
    fun sdk30LegacyAliasNullGetKeyIsTransientUnavailableWithoutContainsAlias() {
        val root = tempFolder.newFolder("l2_sdk30")
        val xml = writeLegacyXml(root)
        val before = xml.readBytes()
        val context = FakeFilesContext(root)
        LegacyFakeKeyStoreSpi.keyByAlias[SecretV2.OLD_MASTER_KEY_ALIAS] = null

        val error = runCatching {
            val reader =
                KeystoreFailureBridge.androidLegacyReader(context, 30) as LegacySecretContainerReader
            reader.readKnownEntries()
        }.exceptionOrNull()

        assertNotNull("getKey == null on sdk 30 must fail the read", error)
        val failure = error!!
        assertTrue(
            "getKey == null on sdk 30 must surface as UnrecoverableKeyException: $failure",
            failure is UnrecoverableKeyException
        )
        assertFalse(
            "getKey == null on sdk 30 is transient, not the permanent subclass: $failure",
            KeystoreFailureBridge.isPermanentUnusableException(failure)
        )
        assertEquals(
            "getKey == null on sdk 30 must report the transient unavailable message: $failure",
            "Legacy secret master key is unavailable",
            failure.message
        )
        assertEquals(
            "the transient unavailable message must classify as possibly transient: $failure",
            SecretFailureKind.POSSIBLY_TRANSIENT,
            SecretFailureClassifier.classify(failure)
        )
        assertEquals(
            "a present alias with a null key must not be probed through containsAlias",
            0,
            LegacyFakeKeyStoreSpi.containsAliasCalls
        )
        assertTrue("the reader must query getKey", LegacyFakeKeyStoreSpi.getKeyCalls.isNotEmpty())
        assertTrue(
            "reading must not remove the legacy alias entry",
            LegacyFakeKeyStoreSpi.keyByAlias.containsKey(SecretV2.OLD_MASTER_KEY_ALIAS)
        )
        assertEquals("reading must not delete the legacy alias", 0, LegacyFakeKeyStoreSpi.deleteCalls)
        assertArrayEquals("the legacy XML bytes must not change", before, xml.readBytes())
    }

    @Test
    fun sdk31AndSdk35LegacyMissingKeyArePermanentlyMissing() {
        for (sdk in listOf(31, 35)) {
            LegacyFakeKeyStoreSpi.reset()
            val root = tempFolder.newFolder("l3_sdk_$sdk")
            val xml = writeLegacyXml(root)
            val before = xml.readBytes()
            val context = FakeFilesContext(root)

            val error = runCatching {
                val reader =
                    KeystoreFailureBridge.androidLegacyReader(context, sdk) as LegacySecretContainerReader
                reader.readKnownEntries()
            }.exceptionOrNull()

            assertNotNull("sdk $sdk: a missing legacy key must fail the read", error)
            val failure = error!!
            assertTrue(
                "sdk $sdk: a missing legacy key must surface as UnrecoverableKeyException: $failure",
                failure is UnrecoverableKeyException
            )
            assertTrue(
                "sdk $sdk: a missing legacy key must be the permanent-unusable subclass: $failure",
                KeystoreFailureBridge.isPermanentUnusableException(failure)
            )
            assertEquals(
                "sdk $sdk: a missing legacy key must report the permanent missing message",
                "Legacy secret master key is missing",
                failure.message
            )
            assertEquals(
                "sdk $sdk: a permanent missing key must classify as confirmed corrupt",
                SecretFailureKind.CONFIRMED_CORRUPT,
                SecretFailureClassifier.classify(failure)
            )
            assertEquals(
                "sdk $sdk: requireLegacyMasterKey must not call containsAlias",
                0,
                LegacyFakeKeyStoreSpi.containsAliasCalls
            )
            assertEquals(
                "sdk $sdk: reading must not delete the legacy alias",
                0,
                LegacyFakeKeyStoreSpi.deleteCalls
            )
            assertArrayEquals("sdk $sdk: the legacy XML bytes must not change", before, xml.readBytes())
        }
    }

    @Test
    fun legacyNonAesKeyIsPermanentlyUnusableAtSdk30AndSdk31() {
        val nonAesKeys: List<Pair<String, Key>> = listOf(
            "hmac" to SecretKeySpec(ByteArray(32), "HmacSHA256"),
            "rsa" to FakeRsaPrivateKey()
        )
        for (sdk in listOf(30, 31)) {
            for ((label, key) in nonAesKeys) {
                LegacyFakeKeyStoreSpi.reset()
                val root = tempFolder.newFolder("l4_${label}_$sdk")
                val xml = writeLegacyXml(root)
                val before = xml.readBytes()
                val context = FakeFilesContext(root)
                LegacyFakeKeyStoreSpi.keyByAlias[SecretV2.OLD_MASTER_KEY_ALIAS] = key

                val error = runCatching {
                    val reader =
                        KeystoreFailureBridge.androidLegacyReader(context, sdk) as LegacySecretContainerReader
                    reader.readKnownEntries()
                }.exceptionOrNull()

                val where = "$label key at sdk $sdk"
                assertNotNull("$where: a non-AES legacy key must fail the read", error)
                val failure = error!!
                assertTrue(
                    "$where: must surface as UnrecoverableKeyException: $failure",
                    failure is UnrecoverableKeyException
                )
                assertTrue(
                    "$where: must be the permanent-unusable subclass: $failure",
                    KeystoreFailureBridge.isPermanentUnusableException(failure)
                )
                assertEquals(
                    "$where: a non-AES key must report the fixed not-an-AES-key message",
                    "Legacy secret master key is not an AES key",
                    failure.message
                )
                assertEquals(
                    "$where: a non-AES key must classify as confirmed corrupt",
                    SecretFailureKind.CONFIRMED_CORRUPT,
                    SecretFailureClassifier.classify(failure)
                )
                assertEquals(
                    "$where: requireLegacyMasterKey must not call containsAlias",
                    0,
                    LegacyFakeKeyStoreSpi.containsAliasCalls
                )
                assertEquals(
                    "$where: exactly one getKey lookup for the legacy alias",
                    listOf(SecretV2.OLD_MASTER_KEY_ALIAS),
                    LegacyFakeKeyStoreSpi.getKeyCalls
                )
                assertEquals(
                    "$where: reading must not delete the legacy alias",
                    0,
                    LegacyFakeKeyStoreSpi.deleteCalls
                )
                assertSame(
                    "$where: the legacy key entry must be untouched",
                    key,
                    LegacyFakeKeyStoreSpi.keyByAlias[SecretV2.OLD_MASTER_KEY_ALIAS]
                )
                assertArrayEquals("$where: the legacy XML bytes must not change", before, xml.readBytes())
            }
        }
    }

    @Test
    fun legacyAesKeyIsAcceptedWithoutContainsAlias() {
        val root = tempFolder.newFolder("l5_aes_key")
        val xml = writeLegacyXml(root)
        val before = xml.readBytes()
        val context = FakeFilesContext(root)
        val oldAlias = SecretV2.OLD_MASTER_KEY_ALIAS
        LegacyFakeKeyStoreSpi.keyByAlias[oldAlias] = aesKey()
        val reader = AndroidLegacySecretContainerReader(context)

        val outcome = runCatching { reader.readKnownEntries() }

        val events = LegacyFakeKeyStoreSpi.aliasEvents.toList()
        val firstOldEvent = events.indexOfFirst {
            it.substringAfter(':', missingDelimiterValue = "") == oldAlias
        }
        assertTrue(
            "the legacy alias must be looked up at least once, events=$events",
            firstOldEvent >= 0
        )
        assertEquals(
            "the first lookup touching the legacy alias must be getKey, not containsAlias: events=$events",
            "getKey:$oldAlias",
            events[firstOldEvent]
        )
        val beforeFirst = events.subList(0, firstOldEvent)
        assertFalse(
            "no containsAlias may happen before the direct getKey: $beforeFirst",
            beforeFirst.contains("containsAlias:$oldAlias")
        )
        assertTrue(
            "an AES master key must be read through getKey",
            LegacyFakeKeyStoreSpi.getKeyCalls.isNotEmpty()
        )
        assertEquals(
            "the first getKey must target the legacy alias: ${LegacyFakeKeyStoreSpi.getKeyCalls}",
            oldAlias,
            LegacyFakeKeyStoreSpi.getKeyCalls.first()
        )
        assertTrue(
            "the legacy alias entry must still exist",
            LegacyFakeKeyStoreSpi.keyByAlias.containsKey(oldAlias)
        )
        assertEquals("reading must not delete the legacy alias", 0, LegacyFakeKeyStoreSpi.deleteCalls)
        assertArrayEquals("the legacy XML bytes must not change", before, xml.readBytes())
        val error = outcome.exceptionOrNull()
        assertFalse(
            "requireLegacyMasterKey must accept the AES key, not reject it: $error",
            error?.message?.contains("Legacy secret master key") == true
        )
    }

    @Test
    fun legacyGetKeyTransientUnrecoverableKeyExceptionPropagatesUnwrappedAndIsRetried() {
        val root = tempFolder.newFolder("l6_transient_ure")
        val xml = writeLegacyXml(root)
        val before = xml.readBytes()
        val context = FakeFilesContext(root)
        LegacyFakeKeyStoreSpi.keyByAlias[SecretV2.OLD_MASTER_KEY_ALIAS] = aesKey()
        val failure = ureFailure(
            "Failed to obtain information about key",
            KeyStoreException("System error")
        )
        LegacyFakeKeyStoreSpi.getKeyFailure = failure
        val reader = AndroidLegacySecretContainerReader(context)

        val error = runCatching { reader.readKnownEntries() }.exceptionOrNull()

        assertNotNull("a transient getKey failure must surface from the read", error)
        assertSame("the getKey failure must propagate unwrapped", failure, error)
        assertEquals(
            "an UnrecoverableKeyException with a KeyStore service cause must be transient",
            SecretFailureKind.POSSIBLY_TRANSIENT,
            SecretFailureClassifier.classify(error!!)
        )

        var calls = 0
        val sleeps = mutableListOf<Long>()
        val retryError = runCatching {
            SecretInitRetry.run(delaysMs = listOf(1L, 2L), sleep = { sleeps += it }) {
                calls++
                reader.readKnownEntries()
            }
        }.exceptionOrNull()

        assertEquals("a transient getKey failure must be retried after each delay", 3, calls)
        assertEquals("the retry loop must use the configured delays", listOf(1L, 2L), sleeps)
        assertSame("the retry loop must end with the same transient failure", failure, retryError)
        assertEquals(
            "retrying must not call containsAlias",
            0,
            LegacyFakeKeyStoreSpi.containsAliasCalls
        )
        assertEquals("reading must not delete the legacy alias", 0, LegacyFakeKeyStoreSpi.deleteCalls)
        assertArrayEquals("the legacy XML bytes must not change", before, xml.readBytes())
    }

    @Test
    fun legacyGetKeyJavaKeyStoreExceptionAndProviderExceptionAreTransient() {
        val failures: List<Pair<String, Throwable>> = listOf(
            "java KeyStoreException" to KeyStoreException("System error"),
            "ProviderException" to ProviderException("keystore service")
        )
        for ((label, failure) in failures) {
            LegacyFakeKeyStoreSpi.reset()
            val root = tempFolder.newFolder("l7_" + label.replace(' ', '_'))
            val xml = writeLegacyXml(root)
            val before = xml.readBytes()
            val context = FakeFilesContext(root)
            LegacyFakeKeyStoreSpi.keyByAlias[SecretV2.OLD_MASTER_KEY_ALIAS] = aesKey()
            LegacyFakeKeyStoreSpi.getKeyFailure = failure
            val reader = AndroidLegacySecretContainerReader(context)

            val error = runCatching { reader.readKnownEntries() }.exceptionOrNull()

            assertNotNull("$label: getKey failure must surface from the read", error)
            val failure = error!!
            assertSame("$label: getKey failure must propagate unwrapped", failure, error)
            assertEquals(
                "$label: must classify as possibly transient",
                SecretFailureKind.POSSIBLY_TRANSIENT,
                SecretFailureClassifier.classify(failure)
            )
            assertEquals(
                "$label: sdk 0 must classify as possibly transient",
                SecretFailureKind.POSSIBLY_TRANSIENT,
                KeystoreFailureBridge.classifyWithSdk(failure, 0)
            )
            assertEquals(
                "$label: sdk 35 must classify as possibly transient",
                SecretFailureKind.POSSIBLY_TRANSIENT,
                KeystoreFailureBridge.classifyWithSdk(failure, 35)
            )
            assertFalse(
                "$label: must not be wrapped into container corruption",
                failure is SecretContainerCorruptedException
            )
            assertFalse(
                "$label: must not become the permanent-unusable subclass",
                KeystoreFailureBridge.isPermanentUnusableException(failure)
            )
            assertEquals(
                "$label: requireLegacyMasterKey must not call containsAlias",
                0,
                LegacyFakeKeyStoreSpi.containsAliasCalls
            )
            assertEquals(
                "$label: reading must not delete the legacy alias",
                0,
                LegacyFakeKeyStoreSpi.deleteCalls
            )
            assertTrue(
                "$label: the legacy alias entry must stay",
                LegacyFakeKeyStoreSpi.keyByAlias.containsKey(SecretV2.OLD_MASTER_KEY_ALIAS)
            )
            assertArrayEquals("$label: the legacy XML bytes must not change", before, xml.readBytes())
        }
    }

    @Test
    fun legacyGetKeyPermanentAuthMessageIsConfirmedCorruptionWithoutRetry() {
        val root = tempFolder.newFolder("l8_permanent_auth")
        val xml = writeLegacyXml(root)
        val before = xml.readBytes()
        val context = FakeFilesContext(root)
        LegacyFakeKeyStoreSpi.keyByAlias[SecretV2.OLD_MASTER_KEY_ALIAS] = aesKey()
        val failure = UnrecoverableKeyException("User changed or deleted their auth credentials")
        LegacyFakeKeyStoreSpi.getKeyFailure = failure
        val reader = AndroidLegacySecretContainerReader(context)

        val error = runCatching { reader.readKnownEntries() }.exceptionOrNull()

        assertNotNull("a permanent getKey failure must surface from the read", error)
        assertSame("a permanent getKey failure must propagate unwrapped", failure, error)
        assertEquals(
            "the permanent auth message must classify as confirmed corrupt",
            SecretFailureKind.CONFIRMED_CORRUPT,
            SecretFailureClassifier.classify(error!!)
        )

        var calls = 0
        val sleeps = mutableListOf<Long>()
        val retryError = runCatching {
            SecretInitRetry.run(delaysMs = listOf(1L, 2L), sleep = { sleeps += it }) {
                calls++
                reader.readKnownEntries()
            }
        }.exceptionOrNull()

        assertEquals("a permanent auth failure must not be retried", 1, calls)
        assertTrue("a permanent auth failure must not sleep: $sleeps", sleeps.isEmpty())
        assertSame("the retry loop must surface the same permanent failure", failure, retryError)
        assertEquals("reading must not delete the legacy alias", 0, LegacyFakeKeyStoreSpi.deleteCalls)
        assertArrayEquals("the legacy XML bytes must not change", before, xml.readBytes())
    }

    // ---------------------------------------------------------------------------------------
    // Migration-level cases (L9-L10)
    // ---------------------------------------------------------------------------------------

    @Test
    fun legacyMigrationTransientKeyFailureKeepsLegacyAndParksInMigrationPendingFallbackThenMigrates() {
        val strings = ResourceFileAppStrings()
        val file = SecretV2.newSecretContainerFile(tempFolder.newFolder("l9_migration"))
        val entries: Map<String, SecretEntry> = linkedMapOf(
            "zotero_api_key" to SecretEntry.Text("legacy-api-key"),
            "onedrive_access_token" to SecretEntry.Text("legacy-access-token"),
            "onedrive_token_expires_at" to SecretEntry.Number(1234L)
        )
        val h = MigrationHarness(file, strings, entries)
        h.legacyReadFailuresRemaining = 3
        h.legacyReadFailureSupplier = {
            ureFailure("Failed to obtain information about key", KeyStoreException("busy"))
        }

        val outcome = h.start()
        val prefs = h.buildPrefs(outcome)

        assertEquals(
            "a transient legacy getKey failure must park migration as transient, not corrupt: " +
                "${outcome.migrationStatus}",
            "TRANSIENT_FAILURE",
            outcome.migrationStatus?.name
        )
        assertEquals(
            "the legacy read must be attempted once per configured delay before giving up",
            3,
            h.legacyReadCalls
        )
        assertEquals(
            "the migration retries must sleep through the configured delays",
            listOf(1L, 2L),
            h.sleeps
        )
        assertEquals(
            "a transient legacy key failure must not destroy the legacy container",
            0,
            h.legacyDestroyerCalls
        )
        assertEquals("the new container must not be destroyed", 0, h.newDestroyerCalls)
        assertEquals("the new container files must not be reset", 0, h.resetCalls)
        assertEquals("the new store must not open while migration is pending", 0, h.openCalls)
        assertFalse(
            "the migration target must not be written after a failed legacy read",
            h.target.exists()
        )
        assertFalse(
            "no new container file may exist after a failed legacy read",
            file.exists()
        )
        assertNotNull("the launch must report a pending migration failure", outcome.initFailure)
        val failure = outcome.initFailure!!
        assertTrue(
            "the init failure must say migration is pending",
            SecretStartupBridge.initFailureMigrationPending(failure)
        )
        assertEquals(
            "the pending migration error type must be the sanitized URE name",
            "UnrecoverableKeyException",
            SecretStartupBridge.initFailureErrorType(failure)
        )
        assertFalse("a pending migration fallback is not persistent", prefs.isSecureStorageAvailable)
        assertEquals("a transient failure must keep the legacy entries", entries, h.legacyEntries)

        // Second launch: the transient Keystore error cleared; same legacy source and target file.
        h.legacyReadFailuresRemaining = 0
        val outcome2 = h.start()
        val prefs2 = h.buildPrefs(outcome2)

        assertEquals(
            "the second launch must migrate once the Keystore transient error clears: " +
                "${outcome2.migrationStatus}",
            "MIGRATED",
            outcome2.migrationStatus?.name
        )
        assertNull("a successful migration opens the store without an init failure", outcome2.initFailure)
        assertEquals(
            "the legacy container is destroyed once after verified migration",
            1,
            h.legacyDestroyerCalls
        )
        assertEquals("exactly one store open after migration", 1, h.openCalls)
        assertEquals("the new target must hold every legacy entry", entries, h.target.readAllEntries())
        assertEquals(
            "the migrated store must return the legacy API key",
            "legacy-api-key",
            outcome2.store.getString("zotero_api_key")
        )
        assertEquals(
            "AppPreferences must read the migrated legacy API key",
            "legacy-api-key",
            prefs2.zoteroApiKey
        )
        assertTrue("a migrated persistent store is secure storage", prefs2.isSecureStorageAvailable)
    }

    @Test
    fun legacyMigrationPermanentLegacyCorruptionStillTakesLegacyCorruptPath() {
        val strings = ResourceFileAppStrings()
        val file = SecretV2.newSecretContainerFile(tempFolder.newFolder("l10_migration"))
        val entries: Map<String, SecretEntry> = linkedMapOf(
            "zotero_api_key" to SecretEntry.Text("legacy-api-key")
        )
        val h = MigrationHarness(file, strings, entries)
        h.legacyReadFailure = KeyPermanentlyInvalidatedException()

        val outcome = h.start()

        assertEquals(
            "confirmed permanent legacy corruption must take the legacy-corrupt path: " +
                "${outcome.migrationStatus}",
            "LEGACY_CORRUPT",
            outcome.migrationStatus?.name
        )
        assertEquals("permanent legacy corruption must not be retried", 1, h.legacyReadCalls)
        assertTrue("permanent legacy corruption must not wait: ${h.sleeps}", h.sleeps.isEmpty())
        assertEquals("the corrupt legacy container is destroyed", 1, h.legacyDestroyerCalls)
        assertEquals("the new store still opens after confirmed legacy corruption", 1, h.openCalls)
        assertNull(
            "confirmed legacy corruption does not block opening the new store",
            outcome.initFailure
        )
    }

    // ---------------------------------------------------------------------------------------
    // Fakes and harness
    // ---------------------------------------------------------------------------------------

    private class MigrationOutcome(val raw: Any) {
        val store: SecretStore get() = SecretStartupBridge.resultSecretStore(raw)
        val initFailure: Any? get() = SecretStartupBridge.resultInitFailure(raw)
        val error: String? get() = SecretStartupBridge.resultError(raw)
        val migrationStatus: LegacyMigrationStatus?
            get() = SecretStartupBridge.resultMigrationStatus(raw)
    }

    private inner class MigrationHarness(
        private val file: File,
        private val strings: AppStrings,
        initialEntries: Map<String, SecretEntry>,
        private val delaysMs: List<Long> = listOf(1L, 2L)
    ) {
        val generalStore = InMemoryGeneralPrefsStore()
        val realKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val keyProvider: SecretKeyProvider = SecretV2.keyProvider(
            loadOrCreateKey = { realKey },
            deleteKey = { true },
            containsKey = { true },
            hardwareStatus = { SecretV2.hardwareStatus(true, false) },
            loadExistingKey = { realKey }
        ) as SecretKeyProvider
        val target = KeystoreSecretMigrationTarget(AtomicFileContainerStorage(file), keyProvider)
        var legacyEntries: Map<String, SecretEntry> = initialEntries
        var legacyExists = true
        var legacyReadFailuresRemaining = 0
        var legacyReadFailure: Throwable? = null
        var legacyReadFailureSupplier: () -> Throwable = {
            ureFailure("Failed to obtain information about key", KeyStoreException("busy"))
        }
        var legacyReadCalls = 0
        var legacyDestroyerCalls = 0
        var newDestroyerCalls = 0
        var resetCalls = 0
        var openCalls = 0
        val sleeps = mutableListOf<Long>()

        val legacyReader: LegacySecretContainerReader = object : LegacySecretContainerReader {
            override fun exists(): Boolean = legacyExists

            override fun readKnownEntries(): Map<String, SecretEntry> {
                legacyReadCalls++
                legacyReadFailure?.let { throw it }
                if (legacyReadFailuresRemaining > 0) {
                    legacyReadFailuresRemaining--
                    throw legacyReadFailureSupplier()
                }
                return legacyEntries.toMap()
            }

            override fun artifactsPresent(): Boolean = true

            override fun readableArtifactsPresent(): Boolean = true
        }

        private fun createStartup(): Any = SecretStartupBridge.createStartup(
            strings = strings,
            generalStore = generalStore,
            legacyReader = legacyReader,
            migrationTarget = target,
            legacyDestroyer = {
                legacyDestroyerCalls++
                if (legacyExists) {
                    legacyExists = false
                    legacyEntries = emptyMap()
                }
                ContainerDestruction(filesGone = true, keyDeleted = true)
            },
            newDestroyer = {
                newDestroyerCalls++
                ContainerDestruction(filesGone = true, keyDeleted = true)
            },
            resetNewContainerFiles = {
                resetCalls++
                file.delete()
                File(file.parentFile, file.name + ".tmp").delete()
                true
            },
            openNewStore = {
                openCalls++
                SecretV2.store(SecretV2.atomicStorage(file), keyProvider, strings)
            },
            legacyArtifactsPresent = { true },
            delaysMs = delaysMs,
            sleep = { sleeps += it },
            recordNonFatal = { _, _ -> }
        )

        fun start(): MigrationOutcome = MigrationOutcome(SecretStartupBridge.start(createStartup()))

        fun buildPrefs(outcome: MigrationOutcome): AppPreferences = AppPreferences(
            secretStore = outcome.store,
            generalStore = generalStore,
            secureStorageError = outcome.error,
            initFailure = outcome.initFailure as? AppPreferences.StoreInitFailure
        )
    }

    /**
     * Scripted AndroidKeyStore SPI shared through its companion so every `KeyStore` instance the
     * provider creates observes the same script. It is a public nested class because
     * `Provider.Service` instantiates the implementation reflectively and requires a public class
     * with a public no-argument constructor.
     */
    class LegacyFakeKeyStoreSpi : KeyStoreSpi() {
        override fun engineGetKey(alias: String?, password: CharArray?): Key? {
            val name = alias.orEmpty()
            getKeyCalls += name
            aliasEvents += "getKey:$name"
            getKeyFailure?.let { throw it }
            return keyByAlias[name]
        }

        override fun engineGetCertificateChain(alias: String?): Array<Certificate>? = null

        override fun engineGetCertificate(alias: String?): Certificate? = null

        override fun engineGetCreationDate(alias: String?): Date? = null

        override fun engineSetKeyEntry(
            alias: String?,
            key: Key?,
            password: CharArray?,
            chain: Array<Certificate>?
        ) = Unit

        override fun engineSetKeyEntry(alias: String?, key: ByteArray?, chain: Array<Certificate>?) = Unit

        override fun engineSetCertificateEntry(alias: String?, cert: Certificate?) = Unit

        override fun engineDeleteEntry(alias: String?) {
            deleteCalls++
            val name = alias.orEmpty()
            aliasEvents += "deleteEntry:$name"
            if (alias != null) keyByAlias.remove(alias)
        }

        override fun engineAliases(): Enumeration<String> =
            Collections.enumeration(ArrayList(keyByAlias.keys))

        override fun engineContainsAlias(alias: String?): Boolean {
            containsAliasCalls++
            val name = alias.orEmpty()
            aliasEvents += "containsAlias:$name"
            return alias != null && keyByAlias.containsKey(alias)
        }

        override fun engineSize(): Int = keyByAlias.size

        override fun engineIsKeyEntry(alias: String?): Boolean =
            alias != null && keyByAlias.containsKey(alias)

        override fun engineIsCertificateEntry(alias: String?): Boolean = false

        override fun engineGetCertificateAlias(cert: Certificate?): String? = null

        override fun engineStore(stream: OutputStream?, password: CharArray?) = Unit

        override fun engineLoad(stream: InputStream?, password: CharArray?) = Unit

        override fun engineLoad(param: KeyStore.LoadStoreParameter?) = Unit

        companion object {
            val keyByAlias: MutableMap<String, Key?> =
                Collections.synchronizedMap(LinkedHashMap<String, Key?>())
            val aliasEvents: MutableList<String> = Collections.synchronizedList(ArrayList())
            val getKeyCalls: MutableList<String> = Collections.synchronizedList(ArrayList())
            var getKeyFailure: Throwable? = null
            var containsAliasCalls: Int = 0
            var deleteCalls: Int = 0

            fun reset() {
                keyByAlias.clear()
                aliasEvents.clear()
                getKeyCalls.clear()
                getKeyFailure = null
                containsAliasCalls = 0
                deleteCalls = 0
            }
        }
    }

    private class LegacyFakeKeyStoreProvider : Provider(
        "KeystoreFailureFakeProvider",
        1.0,
        "Test provider for legacy migration transient key errors"
    ) {
        init {
            put("KeyStore.AndroidKeyStore", LegacyFakeKeyStoreSpi::class.java.name)
        }
    }

    private companion object {
        val LEGACY_KEYSET_HEX: String =
            "12300102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f" +
                "202122232425262728292a2b2c2d2e2f301a4208959aef3a123b0a30747970652e676f6f676c65" +
                "617069732e636f6d2f676f6f676c652e63727970746f2e74696e6b2e41657347636d4b657910" +
                "0118959aef3a2001"
    }
}
