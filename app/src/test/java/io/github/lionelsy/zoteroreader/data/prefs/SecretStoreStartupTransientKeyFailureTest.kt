package io.github.lionelsy.zoteroreader.data.prefs

import android.security.keystore.KeyPermanentlyInvalidatedException
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.KeyStoreException
import java.security.UnrecoverableKeyException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * JVM behaviour of opening the new Keystore container at startup when the key provider reports an
 * `UnrecoverableKeyException` with a transient Keystore service cause, or a permanent failure such
 * as a permanently invalidated key or the permanent-unusable master-key subclass. A transient
 * failure must be retried through [SecretInitRetry] without touching the container; exhausted or
 * permanent failures keep the existing reset-once-then-memory-fallback path and report only the
 * sanitized `UnrecoverableKeyException` type.
 *
 * The startup orchestration and the permanent subclass are resolved through the existing
 * [SecretStartupBridge] and the new [KeystoreFailureBridge] at run time, so the tests compile on
 * the baseline branch and fail with [AssertionError] until the implementation lands. No production
 * source text is read.
 */
class SecretStoreStartupTransientKeyFailureTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val strings = ResourceFileAppStrings()

    private val secretKeyNames = listOf(
        "zotero_api_key",
        "onedrive_access_token",
        "onedrive_refresh_token",
        "onedrive_token_expires_at",
        "onedrive_sign_in_attempt_at",
        "onedrive_pkce_verifier",
        "onedrive_oauth_state",
        "onedrive_oauth_state_created_at",
        "onedrive_account_email",
        "onedrive_account_display_name"
    )

    private fun fullEntries(): Map<String, SecretEntry> = linkedMapOf(
        "zotero_api_key" to SecretEntry.Text("zotero-api-key-秘密🔑"),
        "onedrive_access_token" to SecretEntry.Text("access-token-Abc123-SecretValue"),
        "onedrive_refresh_token" to SecretEntry.Text("refresh-token-Xyz789-SecretValue"),
        "onedrive_token_expires_at" to SecretEntry.Number(Long.MIN_VALUE),
        "onedrive_sign_in_attempt_at" to SecretEntry.Number(0L),
        "onedrive_pkce_verifier" to SecretEntry.Text(""),
        "onedrive_oauth_state" to SecretEntry.Text("oauth-state-SecretValue"),
        "onedrive_oauth_state_created_at" to SecretEntry.Number(Long.MAX_VALUE),
        "onedrive_account_email" to SecretEntry.Text("secret-user@example.com-邮箱"),
        "onedrive_account_display_name" to SecretEntry.Text("显示名 SecretValue")
    )

    private fun secretValues(): List<String> = fullEntries().values.mapNotNull { entry ->
        when (entry) {
            is SecretEntry.Text -> entry.value.takeIf { it.isNotEmpty() }
            is SecretEntry.Number -> null
        }
    }

    private fun assertNoSecretMaterial(text: String?, where: String) {
        if (text == null) return
        val forbidden = secretKeyNames + secretValues()
        forbidden.forEach { token ->
            if (token.isEmpty()) return@forEach
            assertFalse("$where leaked '$token': $text", text.contains(token))
        }
    }

    private fun ureFailure(message: String, cause: Throwable): UnrecoverableKeyException =
        UnrecoverableKeyException(message).also { it.initCause(cause) }

    private fun seedContainer(
        file: File,
        provider: FakeKeyProvider,
        entries: Map<String, SecretEntry> = fullEntries()
    ) {
        file.writeBytes(SecretContainerFormat.sealVersioned(entries, provider.realKey, 0, epoch = 1L))
    }

    // ---------------------------------------------------------------------------------------
    // S1: transient URE retried until it recovers, container untouched and fully readable
    // ---------------------------------------------------------------------------------------

    @Test
    fun transientUnrecoverableKeyOpenFailureRetriesAndReadsExistingContainer() {
        val dir = tempFolder.newFolder("s1_transient_open")
        val file = SecretV2.newSecretContainerFile(dir)
        val provider = FakeKeyProvider()
        val entries = fullEntries()
        seedContainer(file, provider, entries)
        val before = file.readBytes()
        provider.failuresLeft = 2
        val h = TransientKeyHarness(file, provider)

        val outcome = h.start()
        val prefs = h.buildPrefs(outcome)

        assertEquals(
            "two transient failures must be retried once per delay, then succeed",
            3,
            h.openCalls
        )
        assertEquals(
            "the retries must sleep through the configured delays",
            listOf(1L, 2L),
            h.sleeps
        )
        assertEquals("no reset may run while retries are still succeeding", 0, h.resetCalls)
        assertEquals("no destruction may run while retries are still succeeding", 0, h.newDestroyerCalls)
        assertEquals("the master key alias must not be deleted", 0, provider.deleteCalls)
        assertArrayEquals(
            "the existing container file must remain byte-identical",
            before,
            file.readBytes()
        )
        assertNull("a recovered container opens without an init failure", outcome.initFailure)
        assertEquals("NO_LEGACY", outcome.migrationStatus?.name)
        for ((key, entry) in entries) {
            when (entry) {
                is SecretEntry.Text -> assertEquals(
                    "entry $key must read back from the recovered store",
                    entry.value,
                    outcome.store.getString(key)
                )
                is SecretEntry.Number -> assertEquals(
                    "entry $key must read back from the recovered store",
                    entry.value,
                    outcome.store.getLong(key, -1L)
                )
            }
        }
        assertEquals(
            "AppPreferences must expose the recovered API key",
            "zotero-api-key-秘密🔑",
            prefs.zoteroApiKey
        )
        assertTrue("the recovered store is persistent secure storage", prefs.isSecureStorageAvailable)
        assertEquals(
            "one key load attempt per open attempt (initial plus two retries)",
            3,
            provider.keyLoadAttempts
        )
    }

    // ---------------------------------------------------------------------------------------
    // S2: exhausted transient retries reset once and fall back to memory
    // ---------------------------------------------------------------------------------------

    @Test
    fun transientUnrecoverableKeyOpenFailureExhaustsRetriesThenResetsOnceAndFallsBack() {
        val dir = tempFolder.newFolder("s2_exhausted_open")
        val file = SecretV2.newSecretContainerFile(dir)
        val provider = FakeKeyProvider()
        seedContainer(file, provider, fullEntries())
        provider.failuresLeft = Int.MAX_VALUE
        val h = TransientKeyHarness(file, provider)

        val outcome = h.start()
        val prefs = h.buildPrefs(outcome)

        assertEquals(
            "exhausted transient retries must sleep through the configured delays",
            listOf(1L, 2L),
            h.sleeps
        )
        assertEquals(
            "three attempts in the first round plus one reopen after the reset",
            4,
            h.openCalls
        )
        assertEquals("the reset runs exactly once after the retries are exhausted", 1, h.resetCalls)
        assertEquals("both open rounds failing destroys the new container", 1, h.newDestroyerCalls)
        assertFalse("the reset must remove the container file", file.exists())
        assertNotNull("an exhausted transient failure must fall back with an init failure", outcome.initFailure)
        val failure = outcome.initFailure!!
        assertEquals(
            "the fallback error type must be the sanitized URE name",
            "UnrecoverableKeyException",
            SecretStartupBridge.initFailureErrorType(failure)
        )
        assertFalse(
            "an exhausted open failure is not a pending migration",
            SecretStartupBridge.initFailureMigrationPending(failure)
        )
        assertFalse("the fallback store is memory-only", prefs.isSecureStorageAvailable)
        assertNull("the fallback store holds no credential", outcome.store.getString("zotero_api_key"))
        assertEquals(
            "the fake provider alias must not be deleted by the recorded wipe stand-in",
            0,
            provider.deleteCalls
        )
    }

    // ---------------------------------------------------------------------------------------
    // S3: permanently invalidated key skips retries and takes the reset path immediately
    // ---------------------------------------------------------------------------------------

    @Test
    fun permanentKeyInvalidatedFailureSkipsRetriesAndTakesResetPathImmediately() {
        val dir = tempFolder.newFolder("s3_permanent_kpie")
        val file = SecretV2.newSecretContainerFile(dir)
        val provider = FakeKeyProvider()
        seedContainer(file, provider, fullEntries())
        provider.failureSupplier = { SecurityException("wrap", KeyPermanentlyInvalidatedException()) }
        provider.failuresLeft = 2
        val h = TransientKeyHarness(file, provider)

        val outcome = h.start()
        val prefs = h.buildPrefs(outcome)

        assertTrue("a permanently invalidated key must not wait: ${h.sleeps}", h.sleeps.isEmpty())
        assertEquals("two open attempts: the initial failure and one after the reset", 2, h.openCalls)
        assertEquals("the reset runs once", 1, h.resetCalls)
        assertEquals("both permanent failures destroy the new container", 1, h.newDestroyerCalls)
        assertNotNull("a permanent failure falls back with an init failure", outcome.initFailure)
        assertEquals(
            "the fallback error type must stay the security exception name",
            "SecurityException",
            SecretStartupBridge.initFailureErrorType(outcome.initFailure!!)
        )
        assertFalse("the fallback store is memory-only", prefs.isSecureStorageAvailable)
    }

    // ---------------------------------------------------------------------------------------
    // S4: permanent-unusable subclass skips retries and reports the normalized URE type
    // ---------------------------------------------------------------------------------------

    @Test
    fun permanentSubclassFromKeyProviderSkipsRetriesAndReportsUnrecoverableKeyException() {
        val perm = KeystoreFailureBridge.newPermanentUnusableException(
            "Secret master key alias does not hold an AES key"
        )
        val dir = tempFolder.newFolder("s4_permanent_subclass")
        val file = SecretV2.newSecretContainerFile(dir)
        val provider = FakeKeyProvider()
        seedContainer(file, provider, fullEntries())
        provider.failureSupplier = { perm }
        provider.failuresLeft = Int.MAX_VALUE
        val h = TransientKeyHarness(file, provider)

        val outcome = h.start()
        val prefs = h.buildPrefs(outcome)

        assertTrue("a permanent-unusable key must not wait: ${h.sleeps}", h.sleeps.isEmpty())
        assertEquals("two open attempts: the initial failure and one after the reset", 2, h.openCalls)
        assertEquals("the reset runs once", 1, h.resetCalls)
        assertEquals("both permanent failures destroy the new container", 1, h.newDestroyerCalls)
        assertNotNull("a permanent subclass failure falls back with an init failure", outcome.initFailure)
        val failure = outcome.initFailure!!
        val errorType = SecretStartupBridge.initFailureErrorType(failure)
        assertEquals(
            "the permanent subclass must report the normalized UnrecoverableKeyException type: $errorType",
            "UnrecoverableKeyException",
            errorType
        )
        assertFalse("the fallback store is memory-only", prefs.isSecureStorageAvailable)

        val secureError = prefs.secureStorageError.orEmpty()
        assertTrue(
            "the diagnostics must name the sanitized error type: $secureError",
            secureError.contains("UnrecoverableKeyException")
        )
        assertFalse(
            "the diagnostics must not leak the internal subclass name: $secureError",
            secureError.contains("SecretKeyPermanentlyUnusableException")
        )
        assertNoSecretMaterial(secureError, "S4 secureStorageError")

        val firstFailure = h.nonFatals.firstOrNull { it.startsWith("[keystore_init_first]") }
        val fallbackFailure = h.nonFatals.firstOrNull { it.startsWith("[keystore_init_fallback]") }
        assertNotNull("the first open failure must be reported: ${h.nonFatals}", firstFailure)
        assertNotNull("the fallback failure must be reported: ${h.nonFatals}", fallbackFailure)
        assertTrue(
            "the first failure record must carry the normalized type: $firstFailure",
            firstFailure!!.contains("(UnrecoverableKeyException)")
        )
        assertTrue(
            "the fallback failure record must carry the normalized type: $fallbackFailure",
            fallbackFailure!!.contains("(UnrecoverableKeyException)")
        )
        h.nonFatals.forEach { message ->
            assertNoSecretMaterial(message, "S4 nonFatal")
            assertFalse(
                "non-fatal diagnostics must not leak the internal subclass name: $message",
                message.contains("SecretKeyPermanentlyUnusableException")
            )
        }
    }

    // ---------------------------------------------------------------------------------------
    // Fakes and harness
    // ---------------------------------------------------------------------------------------

    private class TransientKeyOutcome(val raw: Any) {
        val store: SecretStore get() = SecretStartupBridge.resultSecretStore(raw)
        val initFailure: Any? get() = SecretStartupBridge.resultInitFailure(raw)
        val error: String? get() = SecretStartupBridge.resultError(raw)
        val migrationStatus: LegacyMigrationStatus?
            get() = SecretStartupBridge.resultMigrationStatus(raw)
    }

    private fun absentLegacyReader(): LegacySecretContainerReader =
        SecretMigrationBridge.legacyReaderProxy(
            exists = { false },
            readKnownEntries = { throw AssertionError("legacy entries must not be read") },
            artifactsPresent = { false },
            readableArtifactsPresent = { false }
        ) as LegacySecretContainerReader

    private fun absentMigrationTarget(): SecretMigrationTarget =
        SecretMigrationBridge.migrationTargetProxy(
            exists = { false },
            readAllEntries = { emptyMap<String, SecretEntry>() },
            writeEntriesAtomically = { _ ->
                throw AssertionError("the migration target must not be written without legacy entries")
            },
            deleteNewContainer = { false }
        ) as SecretMigrationTarget

    private inner class FakeKeyProvider : SecretKeyProvider {
        val realKey: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        var keyLoadAttempts: Int = 0
        var failuresLeft: Int = 0
        var failureSupplier: () -> Throwable = {
            ureFailure("Failed to obtain information about key", KeyStoreException("System error"))
        }
        var deleteCalls: Int = 0
        var containsKeyResult: Boolean = true

        private fun loadKey(): SecretKey {
            keyLoadAttempts++
            if (failuresLeft < 0 || failuresLeft > 0) {
                if (failuresLeft > 0) failuresLeft--
                throw failureSupplier()
            }
            return realKey
        }

        override fun loadOrCreateKey(): SecretKey = loadKey()

        override fun loadExistingKey(): SecretKey = loadKey()

        override fun deleteKey(): Boolean {
            deleteCalls++
            return true
        }

        override fun containsKey(): Boolean = containsKeyResult

        override fun hardwareStatus(): SecretKeyHardwareStatus = SecretKeyHardwareStatus(true, false)

        /**
         * The store and startup bridges accept the provider through the reflection seam. Keeping
         * this property as the provider itself lets checked Keystore exceptions (for example
         * [UnrecoverableKeyException]) propagate unwrapped; a dynamic [java.lang.reflect.Proxy]
         * would wrap them in `UndeclaredThrowableException`.
         */
        val proxy: Any get() = this
    }

    private inner class TransientKeyHarness(
        private val file: File,
        private val provider: FakeKeyProvider,
        private val delaysMs: List<Long> = listOf(1L, 2L)
    ) {
        val sleeps = mutableListOf<Long>()
        val nonFatals = mutableListOf<String>()
        val generalStore = InMemoryGeneralPrefsStore()
        val legacyReader = absentLegacyReader()
        val migrationTarget = absentMigrationTarget()
        var openCalls = 0
        var resetCalls = 0
        var newDestroyerCalls = 0

        var resetResult: () -> Boolean = {
            resetCalls++
            file.delete()
            File(file.parentFile, file.name + ".tmp").delete()
            true
        }

        var openStoreProvider: () -> SecretStore = {
            openCalls++
            SecretV2.store(SecretV2.atomicStorage(file), provider.proxy, strings)
        }

        fun start(): TransientKeyOutcome {
            val startup = SecretStartupBridge.createStartup(
                strings = strings,
                generalStore = generalStore,
                legacyReader = legacyReader,
                migrationTarget = migrationTarget,
                legacyDestroyer = { throw AssertionError("the legacy container must not be destroyed") },
                newDestroyer = {
                    newDestroyerCalls++
                    ContainerDestruction(filesGone = true, keyDeleted = true)
                },
                resetNewContainerFiles = { resetResult() },
                openNewStore = { openStoreProvider() },
                legacyArtifactsPresent = { false },
                delaysMs = delaysMs,
                sleep = { sleeps += it },
                recordNonFatal = { tag, error -> nonFatals += "[$tag] $error" }
            )
            return TransientKeyOutcome(SecretStartupBridge.start(startup))
        }

        fun buildPrefs(outcome: TransientKeyOutcome): AppPreferences = AppPreferences(
            secretStore = outcome.store,
            generalStore = generalStore,
            secureStorageError = outcome.error,
            initFailure = outcome.initFailure as? AppPreferences.StoreInitFailure
        )
    }
}
