package io.github.lionelsy.zoteroreader.data.prefs

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.util.PerfTrace
import io.github.lionelsy.zoteroreader.util.PerfTraceBackend
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * JVM behaviour of the startup orchestration that replaces the legacy EncryptedSharedPreferences
 * init path: legacy-container absence, migration into the new Keystore container, pending wipes,
 * new-container reset/retry, memory fallback, runtime resilience, hardware diagnostics and
 * sanitized diagnostics.
 *
 * Every production type that does not exist yet (`SecretStoreStartup`, `SecretStoreStartupResult`)
 * is resolved at run time through [SecretStartupBridge], so the tests compile on the branch before
 * the implementation lands and fail with an [AssertionError] naming the missing contract. No
 * production source text is read.
 */
class SecretStoreStartupTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val strings = ResourceFileAppStrings()

    private val rawExceptionMarker = "RAW-EXCEPTION-SECRET-7F3A9C"

    private val markerKey: String by lazy { SecretMigrationBridge.verifiedMarkerKey() }
    private val legacyWipeKey: String by lazy { SecretMigrationBridge.keyConstant() }
    private val newWipeKey: String by lazy { SecretMigrationBridge.newContainerWipeKey() }
    private val legacyCleanupKey: String by lazy { SecretMigrationBridge.legacyCleanupKey() }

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

    private fun assertNoSecretMaterial(text: String?, where: String, extraValues: List<String> = emptyList()) {
        if (text == null) return
        val forbidden = secretKeyNames + secretValues() + extraValues + rawExceptionMarker
        forbidden.forEach { token ->
            if (token.isEmpty()) return@forEach
            assertFalse("$where leaked '$token': $text", text.contains(token))
        }
    }

    private fun assertSanitizedOutcome(
        h: StartupHarness,
        outcome: StartupOutcome,
        prefs: AppPreferences,
        where: String
    ) {
        h.nonFatals.forEach { (label, error) ->
            assertNoSecretMaterial(label, "$where nonFatal label")
            assertNoSecretMaterial(error.toString(), "$where nonFatal error")
            var cause = error.cause
            var depth = 0
            while (cause != null && depth < 8) {
                assertNoSecretMaterial(cause.toString(), "$where nonFatal cause")
                cause = cause.cause
                depth++
            }
        }
        assertNoSecretMaterial(outcome.raw.toString(), "$where result")
        assertNoSecretMaterial(outcome.error, "$where result.error")
        assertNoSecretMaterial(outcome.initFailure?.toString(), "$where initFailure")
        assertNoSecretMaterial(outcome.migrationStatus?.name, "$where migrationStatus")
        assertNoSecretMaterial(prefs.secureStorageError, "$where secureStorageError")
        assertNoSecretMaterial(prefs.settingsFlow.value.secureStorageError, "$where snapshot secureStorageError")
    }

    private fun destroyed(): ContainerDestruction =
        ContainerDestruction(filesGone = true, keyDeleted = true)

    private fun survived(record: WipeRecord = WipeRecord.SETTLED): ContainerDestruction =
        ContainerDestruction(filesGone = false, keyDeleted = false, record = record)

    private fun newAesKey(): SecretKey =
        KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private fun realStore(
        file: File,
        provider: FakeKeyProvider,
        appStrings: AppStrings = strings
    ): SecretStore = SecretV2.store(SecretV2.atomicStorage(file), provider.proxy, appStrings)

    // ---------------------------------------------------------------------------------------
    // Fakes
    // ---------------------------------------------------------------------------------------

    private class RecordingGeneralStore(
        private val events: MutableList<String>
    ) : GeneralPrefsStore {
        val stringValues = HashMap<String, String>()
        val longValues = HashMap<String, Long>()
        val booleanValues = HashMap<String, Boolean>()

        var refuseDurable: (String, Boolean) -> Boolean = { _, _ -> false }
        var mutateMemoryOnRefusedDurable: Boolean = false
        var durableThrows: (String, Boolean) -> Boolean = { _, _ -> false }
        var getBooleanThrows: (String) -> Boolean = { false }
        var getBooleanFailureMessage: String = "general preferences read failed"

        fun seedBoolean(key: String, value: Boolean) {
            booleanValues[key] = value
        }

        fun booleanValue(key: String): Boolean? = booleanValues[key]

        override fun getString(key: String): String? = stringValues[key]

        override fun putString(key: String, value: String?) {
            if (value == null) stringValues.remove(key) else stringValues[key] = value
        }

        override fun getLong(key: String, defaultValue: Long): Long = longValues[key] ?: defaultValue

        override fun putLong(key: String, value: Long) {
            longValues[key] = value
        }

        override fun getBoolean(key: String, defaultValue: Boolean): Boolean {
            events += "get:$key"
            if (getBooleanThrows(key)) throw IllegalStateException(getBooleanFailureMessage)
            return booleanValues[key] ?: defaultValue
        }

        override fun putBoolean(key: String, value: Boolean) {
            events += "put:$key=$value"
            booleanValues[key] = value
        }

        override fun putBooleanDurable(key: String, value: Boolean): Boolean {
            if (durableThrows(key, value)) {
                events += "durable:$key=$value:threw"
                throw IllegalStateException("general preferences are broken")
            }
            if (refuseDurable(key, value)) {
                if (mutateMemoryOnRefusedDurable) booleanValues[key] = value
                events += "durable:$key=$value:refused"
                return false
            }
            booleanValues[key] = value
            events += "durable:$key=$value:ok"
            return true
        }

        override fun removeKeys(vararg keys: String) {
            keys.forEach {
                stringValues.remove(it)
                longValues.remove(it)
                booleanValues.remove(it)
            }
        }
    }

    private class FakeKeyProvider(
        private val key: SecretKey,
        var insideSecureHardware: Boolean = true,
        var strongBoxBacked: Boolean = true
    ) {
        var loadCalls = 0
        var deleteCalls = 0
        var containsCalls = 0
        var keyPresent = true

        val proxy: Any = SecretV2.keyProvider(
            loadOrCreateKey = {
                loadCalls++
                key
            },
            deleteKey = {
                deleteCalls++
                keyPresent = false
                true
            },
            containsKey = {
                containsCalls++
                keyPresent
            },
            hardwareStatus = { SecretV2.hardwareStatus(insideSecureHardware, strongBoxBacked) }
        )
    }

    private class HealthyStore(
        override val strings: AppStrings,
        override val isHardwareBackedPersistent: Boolean = true,
        override val isInsideSecureHardware: Boolean = false,
        override val isStrongBoxBacked: Boolean = false
    ) : SecretStore {
        val values = HashMap<String, String>()
        val longs = HashMap<String, Long>()

        fun seedFrom(entries: Map<String, SecretEntry>) {
            entries.forEach { (key, entry) ->
                when (entry) {
                    is SecretEntry.Text -> values[key] = entry.value
                    is SecretEntry.Number -> longs[key] = entry.value
                }
            }
        }

        override fun getString(key: String): String? = values[key]

        override fun putString(key: String, value: String?) {
            if (value == null) values.remove(key) else values[key] = value
        }

        override fun getLong(key: String, defaultValue: Long): Long = longs[key] ?: defaultValue

        override fun putLong(key: String, value: Long) {
            longs[key] = value
        }

        override fun removeKeys(vararg keys: String) {
            keys.forEach {
                values.remove(it)
                longs.remove(it)
            }
        }

        override fun clearAll() {
            values.clear()
            longs.clear()
        }
    }

    private class FlakyDiskStore(override val strings: AppStrings) : SecretStore {
        override val isHardwareBackedPersistent: Boolean = true
        val disk = HashMap<String, String>()
        val diskLongs = HashMap<String, Long>()
        var failure: (() -> Throwable)? = null
        var removalFailure: (() -> Throwable)? = null
        var removeCredentialCalls = 0

        private fun maybeFail() {
            failure?.let { throw it() }
        }

        override fun getString(key: String): String? {
            maybeFail()
            return disk[key]
        }

        override fun putString(key: String, value: String?) {
            maybeFail()
            if (value == null) disk.remove(key) else disk[key] = value
        }

        override fun getLong(key: String, defaultValue: Long): Long {
            maybeFail()
            return diskLongs[key] ?: defaultValue
        }

        override fun putLong(key: String, value: Long) {
            maybeFail()
            diskLongs[key] = value
        }

        override fun removeKeys(vararg keys: String) {
            maybeFail()
            keys.forEach {
                disk.remove(it)
                diskLongs.remove(it)
            }
        }

        override fun removeCredentials(vararg keys: String): CredentialRemoval {
            removeCredentialCalls++
            maybeFail()
            removalFailure?.let { throw it() }
            keys.forEach {
                disk.remove(it)
                diskLongs.remove(it)
            }
            return CredentialRemoval.PERSISTED
        }

        override fun clearAll() {
            maybeFail()
            disk.clear()
            diskLongs.clear()
        }
    }

    private class StartupOutcome(val raw: Any) {
        val store: SecretStore get() = SecretStartupBridge.resultSecretStore(raw)
        val initFailure: Any? get() = SecretStartupBridge.resultInitFailure(raw)
        val error: String? get() = SecretStartupBridge.resultError(raw)
        val migrationStatus: LegacyMigrationStatus? get() = SecretStartupBridge.resultMigrationStatus(raw)
    }

    private class RecordingTraceBackend(
        private val events: MutableList<String>
    ) : PerfTraceBackend {
        private val sections = ArrayDeque<String>()
        private var nowNanos = 0L

        fun advanceMillis(millis: Long) {
            nowNanos += millis * 1_000_000L
        }

        override fun beginSection(name: String) {
            sections.addLast(name)
            events += "trace.begin:$name"
        }

        override fun endSection() {
            val name = sections.removeLastOrNull() ?: "<empty>"
            events += "trace.end:$name"
        }

        override fun beginAsyncSection(name: String, cookie: Int) {
            events += "trace.beginAsync:$name#$cookie"
        }

        override fun endAsyncSection(name: String, cookie: Int) {
            events += "trace.endAsync:$name#$cookie"
        }

        override fun log(tag: String, message: String) {
            events += "trace.log:$tag:$message"
        }

        override fun nanoTime(): Long = nowNanos
    }

    private inner class StartupHarness(
        initialDelaysMs: List<Long> = emptyList()
    ) {
        val appStrings: AppStrings = strings
        val events = mutableListOf<String>()
        val sleeps = mutableListOf<Long>()
        val nonFatals = mutableListOf<Pair<String, Throwable>>()
        val general = RecordingGeneralStore(events)

        var delaysMs: List<Long> = initialDelaysMs
        var sleepHook: (Long) -> Unit = {}

        var legacyExists: Boolean = false
        var legacyExistsFailure: Throwable? = null
        var legacyEntries: Map<String, SecretEntry> = emptyMap()
        var legacyReadFailure: Throwable? = null
        var legacyReadFailuresRemaining: Int = 0
        var legacyReadFailureSupplier: () -> Throwable = { ProviderException("transient legacy read") }
        var legacyArtifactsOverride: Boolean? = null
        var legacyReadableOverride: Boolean? = null

        var targetPresent: Boolean = false
        var targetStored: Map<String, SecretEntry> = emptyMap()
        var targetReadFailure: Throwable? = null
        var targetReadFailuresRemaining: Int = 0
        var targetReadFailureSupplier: () -> Throwable = { ProviderException("transient target read") }
        var targetReadResultOverride: Map<String, SecretEntry>? = null
        var targetWriteFailure: Throwable? = null
        var targetWriteFailuresRemaining: Int = 0
        var targetWriteFailureSupplier: () -> Throwable = { ProviderException("transient target write") }
        var targetDeleteSucceeds: Boolean = true
        var targetDeleteFailure: Throwable? = null

        var legacyDestroyResult: () -> ContainerDestruction = { destroyed() }
        var newDestroyResult: () -> ContainerDestruction = { destroyed() }
        var resetResult: () -> Boolean = { true }
        var openStoreProvider: () -> SecretStore = { HealthyStore(appStrings) }
        var legacyArtifactsPresentProvider: () -> Boolean = { false }

        var legacyDestroyerCalls = 0
        var newDestroyerCalls = 0
        var resetCalls = 0
        var openCalls = 0
        var legacyExistsCalls = 0
        var legacyReadCalls = 0
        var targetExistsCalls = 0
        var targetReadCalls = 0
        var targetWriteCalls = 0
        var targetDeleteCalls = 0
        var legacyArtifactsPresentCalls = 0

        val legacyReader: LegacySecretContainerReader = SecretMigrationBridge.legacyReaderProxy(
            exists = {
                legacyExistsCalls++
                events += "reader.exists"
                legacyExistsFailure?.let { throw it }
                legacyExists
            },
            readKnownEntries = {
                legacyReadCalls++
                events += "reader.read"
                if (legacyReadFailuresRemaining > 0) {
                    legacyReadFailuresRemaining--
                    throw legacyReadFailureSupplier()
                }
                legacyReadFailure?.let { throw it }
                legacyEntries.toMap()
            },
            artifactsPresent = {
                legacyExistsFailure?.let { throw it }
                legacyArtifactsOverride ?: legacyExists
            },
            readableArtifactsPresent = {
                legacyExistsFailure?.let { throw it }
                legacyReadableOverride ?: legacyArtifactsOverride ?: legacyExists
            }
        ) as LegacySecretContainerReader

        val migrationTarget: SecretMigrationTarget = SecretMigrationBridge.migrationTargetProxy(
            exists = {
                targetExistsCalls++
                events += "target.exists"
                targetPresent
            },
            readAllEntries = {
                targetReadCalls++
                events += "target.read"
                if (targetReadFailuresRemaining > 0) {
                    targetReadFailuresRemaining--
                    throw targetReadFailureSupplier()
                }
                targetReadFailure?.let { throw it }
                targetReadResultOverride ?: targetStored.toMap()
            },
            writeEntriesAtomically = { entries ->
                targetWriteCalls++
                events += "target.write"
                if (targetWriteFailuresRemaining > 0) {
                    targetWriteFailuresRemaining--
                    throw targetWriteFailureSupplier()
                }
                targetWriteFailure?.let { throw it }
                targetStored = entries.toMap()
                targetPresent = true
            },
            deleteNewContainer = {
                targetDeleteCalls++
                events += "target.delete"
                targetDeleteFailure?.let { throw it }
                if (targetDeleteSucceeds) {
                    targetPresent = false
                    targetStored = emptyMap()
                }
                targetDeleteSucceeds
            }
        ) as SecretMigrationTarget

        fun start(): StartupOutcome = StartupOutcome(SecretStartupBridge.start(createStartup()))

        fun startWithTrace(isDebugBuild: Boolean, backend: PerfTraceBackend): StartupOutcome {
            val startup = createStartup()
                as? SecretStoreStartup
                ?: throw AssertionError("Startup must be a SecretStoreStartup instance")
            return StartupOutcome(startup.startWithTrace(isDebugBuild, backend))
        }

        private fun createStartup(): Any {
            return SecretStartupBridge.createStartup(
                strings = appStrings,
                generalStore = general,
                legacyReader = legacyReader,
                migrationTarget = migrationTarget,
                legacyDestroyer = {
                    legacyDestroyerCalls++
                    events += "legacyDestroyer"
                    val outcome = legacyDestroyResult()
                    if (outcome.filesGone && outcome.keyDeleted) legacyExists = false
                    outcome
                },
                newDestroyer = {
                    newDestroyerCalls++
                    events += "newDestroyer"
                    newDestroyResult()
                },
                resetNewContainerFiles = {
                    resetCalls++
                    events += "resetNewContainerFiles"
                    resetResult()
                },
                openNewStore = {
                    openCalls++
                    events += "openNewStore"
                    openStoreProvider()
                },
                legacyArtifactsPresent = {
                    legacyArtifactsPresentCalls++
                    events += "legacyArtifactsPresent"
                    legacyArtifactsPresentProvider()
                },
                delaysMs = delaysMs,
                sleep = {
                    sleeps += it
                    sleepHook(it)
                },
                recordNonFatal = { label, error -> nonFatals += label to error }
            )
        }

        fun buildPrefs(outcome: StartupOutcome): AppPreferences {
            val failureValue = outcome.initFailure
            val failure = when (failureValue) {
                null -> null
                is AppPreferences.StoreInitFailure -> failureValue
                else -> throw AssertionError(
                    "SecretStoreStartupResult.initFailure is not AppPreferences.StoreInitFailure: " +
                        failureValue.javaClass.name
                )
            }
            return AppPreferences(
                secretStore = outcome.store,
                generalStore = general,
                secureStorageError = outcome.error,
                initFailure = failure
            )
        }
    }

    private fun indexOf(h: StartupHarness, event: String): Int {
        val index = h.events.indexOf(event)
        assertTrue("missing event '$event' in ${h.events}", index >= 0)
        return index
    }

    // ---------------------------------------------------------------------------------------
    // (1) No legacy container: open the new store without touching legacy or wipe artifacts
    // ---------------------------------------------------------------------------------------

    @Test
    fun missingLegacyContainerOpensNewStoreWithoutTouchingLegacyOrWipeArtifacts() {
        val h = StartupHarness()
        h.legacyExists = false
        h.legacyReadFailure = AssertionError(
            "readKnownEntries must not be called when the legacy container is absent"
        )
        val provider = FakeKeyProvider(newAesKey(), insideSecureHardware = true, strongBoxBacked = true)
        val file = SecretV2.newSecretContainerFile(tempFolder.newFolder("no-backup"))
        h.openStoreProvider = { realStore(file, provider) }

        val outcome = h.start()
        val prefs = h.buildPrefs(outcome)

        assertEquals("legacy entries must not be read", 0, h.legacyReadCalls)
        assertEquals(0, h.legacyDestroyerCalls)
        assertEquals(0, h.resetCalls)
        assertEquals(0, h.newDestroyerCalls)
        assertEquals("the new store is opened exactly once", 1, h.openCalls)
        assertEquals("NO_LEGACY", outcome.migrationStatus?.name)
        assertTrue("the opened store persists", outcome.store.isHardwareBackedPersistent)
        assertTrue("hardware placement is preserved", outcome.store.isInsideSecureHardware)
        assertTrue("StrongBox flag is preserved", outcome.store.isStrongBoxBacked)
        assertEquals("no alias deletion is attempted", 0, provider.deleteCalls)
        assertTrue(prefs.isSecureStorageAvailable)
        assertTrue(prefs.isHardwareBackedKeystore)
        assertTrue(prefs.isStrongBoxBackedKeystore)
        val snapshot = prefs.settingsFlow.value
        assertTrue(snapshot.isSecureStorageAvailable)
        assertTrue(snapshot.isHardwareBackedKeystore)
        assertTrue(snapshot.isStrongBoxBackedKeystore)
        assertNull(outcome.initFailure)
        assertNull(prefs.secureStorageError)
        assertFalse(prefs.savedSecretsMaySurviveWipe)
        assertSanitizedOutcome(h, outcome, prefs, "missing legacy")
    }

    // ---------------------------------------------------------------------------------------
    // (2) New container open: reset corrupt files keeping the alias; bounded transient retries
    // ---------------------------------------------------------------------------------------

    @Test
    fun corruptNewContainerResetsFilesOnceKeepingAliasThenReopens() {
        val dir = tempFolder.newFolder("corrupt-container")
        val file = SecretV2.newSecretContainerFile(dir)
        file.writeBytes(byteArrayOf(0x00, 0x01, 0x02, 0x03, 0x04))
        val provider = FakeKeyProvider(newAesKey(), insideSecureHardware = true, strongBoxBacked = false)
        val ops = mutableListOf<String>()
        val h = StartupHarness()
        h.legacyExists = false
        h.legacyReadFailure = AssertionError("legacy entries must not be read")
        h.resetResult = {
            ops += "reset"
            SecretV2.storageDelete(SecretV2.atomicStorage(file))
        }
        h.openStoreProvider = {
            ops += "open"
            realStore(file, provider)
        }

        val outcome = h.start()
        val prefs = h.buildPrefs(outcome)

        assertEquals(listOf("open", "reset", "open"), ops)
        assertEquals(1, h.resetCalls)
        assertEquals("the store is opened once more after the reset", 2, h.openCalls)
        assertEquals(0, h.newDestroyerCalls)
        assertEquals("the new master key alias must not be deleted", 0, provider.deleteCalls)
        assertTrue("the alias must still be present", provider.keyPresent)
        assertTrue(outcome.store.isHardwareBackedPersistent)
        assertNull(outcome.initFailure)
        assertNull(prefs.secureStorageError)
        outcome.store.putString("zotero_api_key", "fresh-secret")
        assertEquals("fresh-secret", outcome.store.getString("zotero_api_key"))
        assertTrue("the reopened store writes a real container", file.exists())
        val reopened = realStore(file, provider)
        assertEquals("the data persists in the new container", "fresh-secret", reopened.getString("zotero_api_key"))
        assertSanitizedOutcome(h, outcome, prefs, "corrupt new container")
    }

    @Test
    fun transientOpenFailuresRetryWithBoundedSleepsWithoutResetOrDestroy() {
        val dir = tempFolder.newFolder("transient-open")
        val file = SecretV2.newSecretContainerFile(dir)
        val provider = FakeKeyProvider(newAesKey(), insideSecureHardware = true, strongBoxBacked = false)
        val h = StartupHarness(initialDelaysMs = listOf(1L, 2L))
        h.legacyExists = false
        h.legacyReadFailure = AssertionError("legacy entries must not be read")
        h.openStoreProvider = {
            if (h.openCalls <= 2) throw ProviderException("keystore daemon restarted")
            realStore(file, provider)
        }

        val outcome = h.start()
        val prefs = h.buildPrefs(outcome)

        assertEquals(listOf(1L, 2L), h.sleeps)
        assertEquals("one initial attempt plus two retries", 3, h.openCalls)
        assertEquals(0, h.resetCalls)
        assertEquals(0, h.newDestroyerCalls)
        assertEquals(0, h.legacyDestroyerCalls)
        assertTrue(outcome.store.isHardwareBackedPersistent)
        assertNull(outcome.initFailure)
        assertNull(prefs.secureStorageError)
        assertTrue(prefs.isSecureStorageAvailable)
        assertSanitizedOutcome(h, outcome, prefs, "transient open")
    }

    @Test
    fun keystoreReadinessRunsInItsOwnTraceSectionIncludingRetryWaits() {
        val h = StartupHarness(initialDelaysMs = listOf(150L, 400L))
        val backend = RecordingTraceBackend(h.events)
        h.sleepHook = { backend.advanceMillis(it) }
        h.legacyExists = false
        h.openStoreProvider = {
            if (h.openCalls <= 2) throw ProviderException("keystore daemon restarting")
            HealthyStore(h.appStrings)
        }

        val outcome = h.startWithTrace(isDebugBuild = true, backend = backend)

        assertEquals(listOf(150L, 400L), h.sleeps)
        assertEquals("two retries then a successful open", 3, h.openCalls)
        assertNull(outcome.initFailure)
        val begin = h.events.indexOf("trace.begin:$KEYSTORE_READY_TRACE")
        val end = h.events.indexOf("trace.end:$KEYSTORE_READY_TRACE")
        val firstOpen = h.events.indexOf("openNewStore")
        val lastOpen = h.events.lastIndexOf("openNewStore")
        assertEquals("the keystore trace section must start first: ${h.events}", 0, begin)
        assertTrue("the keystore trace section must close: ${h.events}", end > begin)
        assertTrue(
            "the initial open must run inside the keystore trace: ${h.events}",
            firstOpen > begin && firstOpen < end
        )
        assertTrue(
            "the retry open must run inside the keystore trace: ${h.events}",
            lastOpen > begin && lastOpen < end
        )
        assertTrue(
            "the retry wait time must be part of the logged trace duration: ${h.events}",
            h.events.contains(
                "trace.log:${PerfTrace.LOG_TAG}:$KEYSTORE_READY_TRACE 550ms"
            )
        )
    }

    // ---------------------------------------------------------------------------------------
    // (3) Two failed opens: reset once, then destroy new container and fall back to memory
    // ---------------------------------------------------------------------------------------

    @Test
    fun twoCorruptOpensResetOnceThenDestroyNewContainerAndFallBackToMemory() {
        val h = StartupHarness()
        h.legacyExists = false
        h.legacyReadFailure = AssertionError("legacy entries must not be read")
        val corruptDetail = "$rawExceptionMarker zotero_api_key access-token-Abc123-SecretValue"
        h.openStoreProvider = { throw SecretV2.corruption(corruptDetail) }
        h.newDestroyResult = { destroyed() }

        val outcome = h.start()
        val prefs = h.buildPrefs(outcome)

        assertEquals(1, h.resetCalls)
        assertEquals("two open attempts: initial and after reset", 2, h.openCalls)
        assertEquals(1, h.newDestroyerCalls)
        val trueEvent = indexOf(h, "durable:$newWipeKey=true:ok")
        val destroyEvent = indexOf(h, "newDestroyer")
        val falseEvent = indexOf(h, "durable:$newWipeKey=false:ok")
        assertTrue("the wipe record is written true before destruction: ${h.events}", trueEvent < destroyEvent)
        assertTrue("the record is cleared after a successful destruction: ${h.events}", destroyEvent < falseEvent)
        assertFalse(h.general.booleanValue(newWipeKey) == true)
        assertFalse("memory fallback is not persistent", outcome.store.isHardwareBackedPersistent)
        assertFalse(prefs.isSecureStorageAvailable)
        assertFalse(prefs.savedSecretsMaySurviveWipe)
        assertNotNull(outcome.initFailure)
        val errorType = SecretStartupBridge.initFailureErrorType(outcome.initFailure!!)
        assertNotNull("init failure must name an error type", errorType)
        assertTrue(errorType!!.isNotBlank())
        val expected = strings.format(
            R.string.settings_secret_unavailable_init,
            errorType,
            strings[R.string.settings_secret_container_deleted_note]
        )
        assertTrue(
            "error must carry the init message and deleted note: ${prefs.secureStorageError}",
            prefs.secureStorageError.orEmpty().contains(expected)
        )
        assertTrue(
            "snapshot error must carry the deleted note: ${prefs.settingsFlow.value.secureStorageError}",
            prefs.settingsFlow.value.secureStorageError.orEmpty()
                .contains(strings[R.string.settings_secret_container_deleted_note])
        )
        assertFalse(prefs.settingsFlow.value.isSecureStorageAvailable)
        assertNoSecretMaterial(prefs.secureStorageError, "two-failed-opens secureStorageError")
        assertSanitizedOutcome(h, outcome, prefs, "two failed opens")
    }

    @Test
    fun destructionFailureAfterTwoFailedOpensKeepsRecordAndSignOutReportsLeftBehind() {
        val h = StartupHarness()
        h.legacyExists = false
        h.legacyReadFailure = AssertionError("legacy entries must not be read")
        h.openStoreProvider = { throw SecretV2.corruption("corrupt container") }
        var destructionSucceeds = false
        h.newDestroyResult = { if (destructionSucceeds) destroyed() else survived() }

        val outcome = h.start()
        val prefs = h.buildPrefs(outcome)

        assertEquals(1, h.resetCalls)
        assertEquals(2, h.openCalls)
        assertEquals(1, h.newDestroyerCalls)
        assertTrue("the wipe record stays while the key survives", h.general.booleanValue(newWipeKey) == true)
        assertFalse(prefs.isSecureStorageAvailable)
        assertTrue(prefs.savedSecretsMaySurviveWipe)
        assertTrue(prefs.wipeRetryIsRecorded)

        val removal = prefs.signOutOneDriveSession()
        assertEquals(
            "a surviving container means the sign-out may come back at the next launch",
            CredentialRemoval.SAVED_CREDENTIALS_LEFT_BEHIND,
            removal
        )
        assertTrue(prefs.savedSecretsMaySurviveWipe)
        assertTrue("the record must stay for the next launch", h.general.booleanValue(newWipeKey) == true)
        assertEquals("sign-out retried destruction", 2, h.newDestroyerCalls)

        destructionSucceeds = true
        val wipe = prefs.clearAllSecrets()
        assertTrue("clear-all retries destruction and succeeds: ${wipe.failure}", wipe.isSuccess)
        assertFalse(prefs.savedSecretsMaySurviveWipe)
        assertFalse("a successful retry clears the record", h.general.booleanValue(newWipeKey) == true)
        assertEquals(3, h.newDestroyerCalls)
        assertSanitizedOutcome(h, outcome, prefs, "destruction failure")
    }

    // ---------------------------------------------------------------------------------------
    // (4) Pending wipe records handled before migration and open
    // ---------------------------------------------------------------------------------------

    @Test
    fun pendingNewContainerWipeRunsDestroyerAndClearsRecordBeforeMigrationAndOpen() {
        val h = StartupHarness()
        h.general.seedBoolean(newWipeKey, true)
        h.legacyExists = false
        h.legacyReadFailure = AssertionError("legacy entries must not be read")
        h.newDestroyResult = { destroyed() }
        h.openStoreProvider = { HealthyStore(strings, isHardwareBackedPersistent = true) }

        val outcome = h.start()
        val prefs = h.buildPrefs(outcome)

        assertEquals("the recorded destruction runs once", 1, h.newDestroyerCalls)
        assertEquals("the old container is not destroyed for a new-container record", 0, h.legacyDestroyerCalls)
        assertEquals(0, h.legacyReadCalls)
        assertEquals("the new store opens after the wipe finishes", 1, h.openCalls)
        val recordTrue = indexOf(h, "durable:$newWipeKey=true:ok")
        val destroy = indexOf(h, "newDestroyer")
        val recordFalse = indexOf(h, "durable:$newWipeKey=false:ok")
        val legacyProbe = indexOf(h, "reader.exists")
        val open = indexOf(h, "openNewStore")
        assertTrue("record true must precede the destroyer: ${h.events}", recordTrue < destroy)
        assertTrue("record false must follow the destroyer: ${h.events}", destroy < recordFalse)
        assertTrue("migration probes must come after the record is cleared: ${h.events}", recordFalse < legacyProbe)
        assertTrue("open must come after migration probes: ${h.events}", legacyProbe < open)
        assertFalse(h.general.booleanValue(newWipeKey) == true)
        assertTrue(outcome.store.isHardwareBackedPersistent)
        assertNull(outcome.initFailure)
        assertNull(prefs.secureStorageError)
        assertEquals("NO_LEGACY", outcome.migrationStatus?.name)
        assertSanitizedOutcome(h, outcome, prefs, "pending new wipe success")
    }

    @Test
    fun pendingNewContainerWipeFailureBlocksMigrationAndOpen() {
        val h = StartupHarness()
        h.general.seedBoolean(newWipeKey, true)
        h.legacyExists = false
        h.newDestroyResult = { survived() }
        h.openStoreProvider = { throw AssertionError("openNewStore must not be called") }

        val outcome = h.start()
        val prefs = h.buildPrefs(outcome)

        assertEquals(1, h.newDestroyerCalls)
        assertEquals(0, h.openCalls)
        assertEquals(0, h.legacyExistsCalls)
        assertEquals(0, h.legacyReadCalls)
        assertEquals(0, h.targetExistsCalls)
        assertEquals(0, h.targetReadCalls)
        assertEquals(0, h.targetWriteCalls)
        assertEquals(0, h.legacyDestroyerCalls)
        assertFalse(outcome.store.isHardwareBackedPersistent)
        assertFalse(prefs.isSecureStorageAvailable)
        assertTrue(prefs.savedSecretsMaySurviveWipe)
        assertNotNull(outcome.initFailure)
        assertEquals(
            "CONTAINER_STILL_READABLE",
            SecretStartupBridge.initFailurePendingWipe(outcome.initFailure!!)
        )
        val expected = strings.format(
            R.string.settings_secret_pending_wipe_failed,
            strings[R.string.settings_secret_container_delete_failed_note]
        )
        assertTrue(
            "error must carry the pending-wipe failure and failed note: ${prefs.secureStorageError}",
            prefs.secureStorageError.orEmpty().contains(expected)
        )
        assertTrue("the record stays on disk", h.general.booleanValue(newWipeKey) == true)
        assertSanitizedOutcome(h, outcome, prefs, "pending new wipe failure")
    }

    @Test
    fun staleNewContainerWipeRecordStaysInMemoryAndSaysRecordStuck() {
        val h = StartupHarness()
        h.general.seedBoolean(newWipeKey, true)
        h.general.refuseDurable = { key, value -> key == newWipeKey && !value }
        h.legacyExists = false
        h.newDestroyResult = { destroyed() }
        h.openStoreProvider = { throw AssertionError("openNewStore must not be called") }

        val outcome = h.start()
        val prefs = h.buildPrefs(outcome)

        assertEquals(1, h.newDestroyerCalls)
        assertEquals(0, h.openCalls)
        assertEquals(0, h.legacyExistsCalls)
        assertFalse(outcome.store.isHardwareBackedPersistent)
        assertFalse(prefs.isSecureStorageAvailable)
        assertFalse("the container is gone, so no secret can survive", prefs.savedSecretsMaySurviveWipe)
        assertNotNull(outcome.initFailure)
        assertEquals("RECORD_STUCK", SecretStartupBridge.initFailurePendingWipe(outcome.initFailure!!))
        assertTrue(
            "error must contain the record-stuck note: ${prefs.secureStorageError}",
            prefs.secureStorageError.orEmpty()
                .contains(strings[R.string.settings_secret_pending_wipe_record_stuck])
        )
        assertTrue("the record the disk refused to clear stays", h.general.booleanValue(newWipeKey) == true)
        assertSanitizedOutcome(h, outcome, prefs, "stale new wipe record")
    }

    @Test
    fun pendingLegacyWipeDestroysOnlyLegacyContainerAndDoesNotReadEntries() {
        val h = StartupHarness()
        h.general.seedBoolean(legacyWipeKey, true)
        h.legacyExists = true
        h.legacyEntries = fullEntries()
        h.legacyReadFailure = AssertionError("legacy entries must not be read after a legacy wipe record")
        h.legacyDestroyResult = { destroyed() }
        h.openStoreProvider = { HealthyStore(strings) }

        val outcome = h.start()
        val prefs = h.buildPrefs(outcome)

        assertEquals(1, h.legacyDestroyerCalls)
        assertEquals("only the legacy container is destroyed", 0, h.newDestroyerCalls)
        assertEquals("the old entries are not read for migration", 0, h.legacyReadCalls)
        assertEquals(1, h.openCalls)
        assertFalse(h.general.booleanValue(legacyWipeKey) == true)
        assertFalse(h.general.booleanValue(newWipeKey) == true)
        assertFalse(h.general.booleanValue(legacyCleanupKey) == true)
        assertNull("no credential of the wiped legacy container may come back", prefs.zoteroApiKey)
        assertNull(prefs.oneDriveAccessToken)
        assertTrue(outcome.store.isHardwareBackedPersistent)
        assertEquals("NO_LEGACY", outcome.migrationStatus?.name)
        assertSanitizedOutcome(h, outcome, prefs, "pending legacy wipe")
    }

    @Test
    fun legacyPendingWipeFallback_completeClearAllKeepsNewContainerMarkerAndStaysBlocked() {
        val h = StartupHarness()
        h.general.seedBoolean(legacyWipeKey, true)
        h.general.seedBoolean(newWipeKey, true)
        h.legacyExists = true
        h.legacyDestroyResult = { survived() }
        h.openStoreProvider = { throw AssertionError("openNewStore must not be called") }

        val outcome = h.start()
        val prefs = h.buildPrefs(outcome)

        assertNotNull("the unfinished legacy wipe must leave the launch in fallback", outcome.initFailure)
        assertFalse(outcome.store.isHardwareBackedPersistent)
        assertTrue("the new-container marker must still be recorded", h.general.booleanValue(newWipeKey) == true)
        assertTrue(
            "the new-container marker must block imports on this launch",
            CredentialResilienceBridge.pendingImportRollbackWipeFlag(prefs)
        )
        assertEquals("the legacy wipe attempt must have run", 1, h.legacyDestroyerCalls)
        assertEquals("the legacy fallback must not touch the new container", 0, h.newDestroyerCalls)

        h.legacyDestroyResult = { destroyed() }
        val wipe = prefs.clearAllSecrets()

        assertTrue("clear-all must destroy the legacy container and succeed: ${wipe.failure}", wipe.isSuccess)
        assertTrue(wipe.memoryCleared && wipe.diskCleared)
        assertFalse(prefs.savedSecretsMaySurviveWipe)
        assertFalse(h.general.booleanValue(legacyWipeKey) == true)
        assertTrue(
            "a legacy-only clear-all must keep the new-container marker recorded",
            h.general.booleanValue(newWipeKey) == true
        )
        assertTrue(
            "a legacy-only clear-all must keep the in-process block",
            CredentialResilienceBridge.pendingImportRollbackWipeFlag(prefs)
        )
        assertTrue(
            "a legacy-only clear-all must never write the new-container marker false, got ${h.events}",
            h.events.none { it.startsWith("durable:$newWipeKey=false") }
        )
        assertFalse(CredentialResilienceBridge.canPersistCredentials(prefs))
    }

    @Test
    fun legacyPendingWipeFallback_withRecordStuckClearAllKeepsNewContainerMarker() {
        val h = StartupHarness()
        h.general.seedBoolean(legacyWipeKey, true)
        h.general.seedBoolean(newWipeKey, true)
        h.general.refuseDurable = { key, value -> key == legacyWipeKey && !value }
        h.legacyExists = true
        h.legacyDestroyResult = { survived() }
        h.openStoreProvider = { throw AssertionError("openNewStore must not be called") }

        val outcome = h.start()
        val prefs = h.buildPrefs(outcome)

        assertNotNull("the unfinished legacy wipe must leave the launch in fallback", outcome.initFailure)
        h.legacyDestroyResult = { destroyed() }
        val wipe = prefs.clearAllSecrets()

        assertTrue("clear-all must destroy the legacy container: ${wipe.failure}", wipe.diskCleared)
        assertTrue(
            "a refused legacy record clear keeps the legacy record",
            h.general.booleanValue(legacyWipeKey) == true
        )
        assertTrue(
            "a legacy-only clear-all must keep the new-container marker recorded",
            h.general.booleanValue(newWipeKey) == true
        )
        assertTrue(
            "a legacy-only clear-all must keep the in-process block",
            CredentialResilienceBridge.pendingImportRollbackWipeFlag(prefs)
        )
        assertTrue(
            "a legacy-only clear-all must never write the new-container marker false, got ${h.events}",
            h.events.none { it.startsWith("durable:$newWipeKey=false") }
        )
        assertFalse(CredentialResilienceBridge.canPersistCredentials(prefs))
    }

    @Test
    fun newPendingWipeFallback_completeClearAllWithdrawsNewContainerMarker() {
        val h = StartupHarness()
        h.general.seedBoolean(newWipeKey, true)
        h.legacyExists = false
        h.newDestroyResult = { survived() }
        h.openStoreProvider = { throw AssertionError("openNewStore must not be called") }

        val outcome = h.start()
        val prefs = h.buildPrefs(outcome)

        assertNotNull("the unfinished new-container wipe must leave the launch in fallback", outcome.initFailure)
        assertEquals("the new wipe attempt must have run", 1, h.newDestroyerCalls)
        assertEquals("no legacy destroyer may run for a new-container wipe", 0, h.legacyDestroyerCalls)
        assertTrue(h.general.booleanValue(newWipeKey) == true)
        assertTrue(
            "the new-container marker must block imports on this launch",
            CredentialResilienceBridge.pendingImportRollbackWipeFlag(prefs)
        )

        h.newDestroyResult = { destroyed() }
        val wipe = prefs.clearAllSecrets()

        assertTrue("clear-all must destroy the new container and succeed: ${wipe.failure}", wipe.isSuccess)
        assertTrue(wipe.memoryCleared && wipe.diskCleared && wipe.diskContainerDeleted)
        assertFalse(
            "a complete new-container clear-all must clear the marker",
            h.general.booleanValue(newWipeKey) == true
        )
        assertFalse(
            "a complete new-container clear-all must clear the in-process marker flag",
            CredentialResilienceBridge.pendingImportRollbackWipeFlag(prefs)
        )
        assertTrue(
            "the complete new-container wipe must write the marker false, got ${h.events}",
            h.events.any { it == "durable:$newWipeKey=false:ok" }
        )
        assertFalse(
            "a store still in the pending-wipe fallback must stay blocked for this run after withdrawal",
            CredentialResilienceBridge.canPersistCredentials(prefs)
        )
    }

    // ---------------------------------------------------------------------------------------
    // (5) Legacy migration branches
    // ---------------------------------------------------------------------------------------

    @Test
    fun migratedLegacyContainerIsWrittenReadBackOldDestroyedAndOpenedPersistently() {
        val entries = fullEntries()
        val h = StartupHarness()
        h.legacyExists = true
        h.legacyEntries = entries
        h.targetPresent = false
        h.legacyDestroyResult = { destroyed() }
        h.openStoreProvider = {
            val store = HealthyStore(strings)
            store.seedFrom(h.targetStored)
            store
        }

        val outcome = h.start()
        val prefs = h.buildPrefs(outcome)

        assertEquals("MIGRATED", outcome.migrationStatus?.name)
        assertEquals("the new target holds every known key", entries, h.targetStored)
        assertEquals("one atomic batch write", 1, h.targetWriteCalls)
        assertEquals("independent readback follows the write", 1, h.targetReadCalls)
        assertEquals("legacy container destroyed once", 1, h.legacyDestroyerCalls)
        assertEquals(1, h.legacyReadCalls)
        assertEquals("the migration marker is durably true", true, h.general.booleanValue(markerKey))
        assertEquals(1, h.openCalls)
        assertTrue(outcome.store.isHardwareBackedPersistent)
        assertTrue(prefs.isSecureStorageAvailable)
        assertNull(prefs.secureStorageError)
        assertEquals("zotero-api-key-秘密🔑", prefs.zoteroApiKey)
        assertEquals(Long.MIN_VALUE, prefs.oneDriveTokenExpiresAt)
        assertEquals("显示名 SecretValue", prefs.oneDriveAccountDisplayName)
        assertFalse(h.general.booleanValue(legacyCleanupKey) == true)
        assertSanitizedOutcome(h, outcome, prefs, "migrated")
    }

    @Test
    fun corruptLegacyContainerDoesNotWriteTargetAndStillOpensPersistentNewStore() {
        val h = StartupHarness()
        h.legacyExists = true
        h.legacyEntries = fullEntries()
        h.legacyReadFailure = SecretV2.corruption("$rawExceptionMarker zotero_api_key")
        h.legacyDestroyResult = { destroyed() }
        h.openStoreProvider = { HealthyStore(strings) }

        val outcome = h.start()
        val prefs = h.buildPrefs(outcome)

        assertEquals("LEGACY_CORRUPT", outcome.migrationStatus?.name)
        assertEquals(1, h.legacyReadCalls)
        assertEquals("nothing may be written to the new target", 0, h.targetWriteCalls)
        assertTrue(h.targetStored.isEmpty())
        assertEquals("the corrupt legacy container is destroyed", 1, h.legacyDestroyerCalls)
        assertFalse(h.general.booleanValue(legacyCleanupKey) == true)
        assertEquals("the new store opens even after corrupt legacy", 1, h.openCalls)
        assertTrue(outcome.store.isHardwareBackedPersistent)
        assertTrue(prefs.isSecureStorageAvailable)
        assertFalse("the user is not forced into memory", prefs.savedSecretsMaySurviveWipe)
        assertNull(outcome.initFailure)
        assertNull(prefs.secureStorageError)
        assertSanitizedOutcome(h, outcome, prefs, "corrupt legacy")
    }

    @Test
    fun transientMigrationFailureStaysInMemoryAndClearAllClearsDeletedNote() {
        val h = StartupHarness()
        h.legacyExists = true
        h.legacyEntries = fullEntries()
        h.legacyReadFailure = ProviderException("$rawExceptionMarker zotero_api_key access-token-Abc123-SecretValue")
        h.legacyDestroyResult = { destroyed() }
        h.openStoreProvider = { throw AssertionError("openNewStore must not be called when migration failed") }

        val outcome = h.start()
        val prefs = h.buildPrefs(outcome)

        assertEquals("TRANSIENT_FAILURE", outcome.migrationStatus?.name)
        assertEquals(0, h.openCalls)
        assertEquals(0, h.targetWriteCalls)
        assertTrue(h.targetStored.isEmpty())
        assertEquals("the legacy container is not destroyed before a user action", 0, h.legacyDestroyerCalls)
        assertFalse(outcome.store.isHardwareBackedPersistent)
        assertFalse(prefs.isSecureStorageAvailable)
        assertNotNull(outcome.initFailure)
        assertTrue(
            "the launch must report a pending migration",
            SecretStartupBridge.initFailureMigrationPending(outcome.initFailure!!)
        )
        assertTrue("the legacy container may still hold saved secrets", prefs.savedSecretsMaySurviveWipe)
        val errorBefore = prefs.secureStorageError.orEmpty()
        assertTrue(
            "error must mention the surviving container with retry: $errorBefore",
            errorBefore.contains(strings[R.string.settings_secret_container_delete_failed_note])
        )
        assertFalse(
            "error must not claim the container is deleted: $errorBefore",
            errorBefore.contains(strings[R.string.settings_secret_container_deleted_note])
        )
        assertSanitizedOutcome(h, outcome, prefs, "transient migration failure")

        val wipe = prefs.clearAllSecrets()
        assertTrue("clear-all destroys the readable legacy container and succeeds: ${wipe.failure}", wipe.isSuccess)
        assertFalse(prefs.savedSecretsMaySurviveWipe)
        assertTrue("clear-all must run the legacy destroyer", h.legacyDestroyerCalls >= 1)
        val errorAfter = prefs.secureStorageError.orEmpty()
        val snapshotAfter = prefs.settingsFlow.value.secureStorageError.orEmpty()
        assertTrue(
            "error after clear-all must say the container was destroyed: $errorAfter",
            errorAfter.contains(strings[R.string.settings_secret_container_deleted_note])
        )
        assertFalse(
            "error after clear-all must drop the failed note: $errorAfter",
            errorAfter.contains(strings[R.string.settings_secret_container_delete_failed_note])
        )
        assertTrue(
            "snapshot error after clear-all must say the container was destroyed: $snapshotAfter",
            snapshotAfter.contains(strings[R.string.settings_secret_container_deleted_note])
        )
        assertFalse(
            "snapshot error after clear-all must drop the failed note: $snapshotAfter",
            snapshotAfter.contains(strings[R.string.settings_secret_container_delete_failed_note])
        )
        assertFalse(h.general.booleanValue(legacyWipeKey) == true)
        assertFalse(h.general.booleanValue(legacyCleanupKey) == true)
        assertSanitizedOutcome(h, outcome, prefs, "transient migration failure after clear-all")
    }

    @Test
    fun transientMigrationFailureStaysInMemoryAndSignOutClearsDeletedNote() {
        val h = StartupHarness()
        h.legacyExists = true
        h.legacyEntries = fullEntries()
        h.legacyReadFailure = ProviderException("$rawExceptionMarker zotero_api_key")
        h.legacyDestroyResult = { destroyed() }
        h.openStoreProvider = { throw AssertionError("openNewStore must not be called when migration failed") }

        val outcome = h.start()
        val prefs = h.buildPrefs(outcome)
        assertTrue(prefs.savedSecretsMaySurviveWipe)
        assertTrue(
            prefs.secureStorageError.orEmpty()
                .contains(strings[R.string.settings_secret_container_delete_failed_note])
        )

        val removal = prefs.signOutOneDriveSession()
        assertEquals(
            "destroying the readable legacy container clears all saved credentials",
            CredentialRemoval.SAVED_CREDENTIALS_CLEARED,
            removal
        )
        assertFalse(prefs.savedSecretsMaySurviveWipe)
        assertTrue(h.legacyDestroyerCalls >= 1)
        val errorAfter = prefs.secureStorageError.orEmpty()
        val snapshotAfter = prefs.settingsFlow.value.secureStorageError.orEmpty()
        assertTrue(errorAfter.contains(strings[R.string.settings_secret_container_deleted_note]))
        assertFalse(errorAfter.contains(strings[R.string.settings_secret_container_delete_failed_note]))
        assertTrue(snapshotAfter.contains(strings[R.string.settings_secret_container_deleted_note]))
        assertFalse(snapshotAfter.contains(strings[R.string.settings_secret_container_delete_failed_note]))
        assertSanitizedOutcome(h, outcome, prefs, "transient migration failure after sign-out")
    }

    @Test
    fun verificationFailureStaysInMemoryPendingMigrationWithNoTargetContent() {
        val h = StartupHarness()
        h.legacyExists = true
        h.legacyEntries = fullEntries()
        h.targetReadResultOverride = linkedMapOf("zotero_api_key" to SecretEntry.Text("different"))
        h.legacyDestroyResult = { destroyed() }
        h.openStoreProvider = { throw AssertionError("openNewStore must not be called when verification failed") }

        val outcome = h.start()
        val prefs = h.buildPrefs(outcome)

        assertEquals("VERIFICATION_FAILED", outcome.migrationStatus?.name)
        assertEquals(0, h.openCalls)
        assertEquals("the mismatched batch is rolled back", 1, h.targetDeleteCalls)
        assertTrue("nothing from the legacy container remains in the target", h.targetStored.isEmpty())
        assertEquals("legacy is untouched before a user action", 0, h.legacyDestroyerCalls)
        assertFalse(outcome.store.isHardwareBackedPersistent)
        assertFalse(prefs.isSecureStorageAvailable)
        assertNotNull(outcome.initFailure)
        assertTrue(SecretStartupBridge.initFailureMigrationPending(outcome.initFailure!!))
        assertTrue(prefs.savedSecretsMaySurviveWipe)
        val error = prefs.secureStorageError.orEmpty()
        assertTrue(error.contains(strings[R.string.settings_secret_container_delete_failed_note]))
        assertFalse(error.contains(strings[R.string.settings_secret_container_deleted_note]))
        assertSanitizedOutcome(h, outcome, prefs, "verification failure")
    }

    @Test
    fun unrecordedDestructionFailureAfterMigrationFailureReportsUnrecordedNote() {
        val h = StartupHarness()
        h.legacyExists = true
        h.legacyEntries = fullEntries()
        h.legacyReadFailure = ProviderException("transient legacy read")
        h.general.refuseDurable = { _, _ -> true }
        h.legacyDestroyResult = { survived() }
        h.openStoreProvider = { throw AssertionError("openNewStore must not be called when migration failed") }

        val outcome = h.start()
        val prefs = h.buildPrefs(outcome)
        assertTrue(prefs.savedSecretsMaySurviveWipe)
        assertTrue(
            prefs.secureStorageError.orEmpty()
                .contains(strings[R.string.settings_secret_container_delete_failed_note])
        )

        val wipe = prefs.clearAllSecrets()
        assertFalse("a failed destruction must not be reported as success", wipe.isSuccess)
        assertTrue("the legacy container is still readable", prefs.savedSecretsMaySurviveWipe)
        assertFalse("the disk refused the wipe record", prefs.wipeRetryIsRecorded)
        val error = prefs.secureStorageError.orEmpty()
        assertTrue(
            "error must carry the unrecorded failed note: $error",
            error.contains(strings[R.string.settings_secret_container_delete_failed_unrecorded_note])
        )
        assertFalse(
            "error must not claim the container was destroyed: $error",
            error.contains(strings[R.string.settings_secret_container_deleted_note])
        )
        assertFalse(
            "error must not promise a retry: $error",
            error.contains(strings[R.string.settings_secret_container_delete_failed_note])
        )
        assertSanitizedOutcome(h, outcome, prefs, "unrecorded failure")
    }

    @Test
    fun committedMarkerTrueNewContainerFailuresStillTakeTheOpenPath() {
        fun runScenario(label: String, failure: Throwable, expected: String) {
            val h = StartupHarness()
            h.general.seedBoolean(markerKey, true)
            h.legacyExists = true
            h.legacyEntries = fullEntries()
            h.targetPresent = true
            h.targetStored = fullEntries()
            h.targetReadFailure = failure
            h.openStoreProvider = {
                HealthyStore(
                    strings,
                    isHardwareBackedPersistent = true,
                    isInsideSecureHardware = true
                )
            }

            val outcome = h.start()
            val prefs = h.buildPrefs(outcome)

            assertEquals("$label status", expected, outcome.migrationStatus?.name)
            assertEquals("$label must open the new store", 1, h.openCalls)
            assertEquals("$label must not destroy legacy before cleanup", 0, h.legacyDestroyerCalls)
            assertEquals("$label target must not be written", 0, h.targetWriteCalls)
            assertTrue("$label store persists", outcome.store.isHardwareBackedPersistent)
            assertTrue("$label secure storage available", prefs.isSecureStorageAvailable)
            assertNull("$label initFailure", outcome.initFailure)
            assertSanitizedOutcome(h, outcome, prefs, "$label marker true")
        }

        runScenario(
            "NEW_CONTAINER_CORRUPT",
            SecretV2.corruption("$rawExceptionMarker zotero_api_key"),
            "NEW_CONTAINER_CORRUPT"
        )
        runScenario(
            "TRANSIENT_FAILURE",
            ProviderException("$rawExceptionMarker access-token-Abc123-SecretValue"),
            "TRANSIENT_FAILURE"
        )
    }

    @Test
    fun pendingLegacyCleanupStillOpensPersistentStoreWithResidualFlag() {
        val h = StartupHarness()
        h.general.seedBoolean(legacyCleanupKey, true)
        h.legacyExists = true
        h.legacyDestroyResult = { survived() }
        h.openStoreProvider = { HealthyStore(strings, isHardwareBackedPersistent = true) }

        val outcome = h.start()
        val prefs = h.buildPrefs(outcome)

        assertEquals("LEGACY_CLEANUP_PENDING", outcome.migrationStatus?.name)
        assertEquals(1, h.openCalls)
        assertTrue("the store stays persistent", outcome.store.isHardwareBackedPersistent)
        assertTrue(prefs.isSecureStorageAvailable)
        assertTrue("a readable legacy container remains", prefs.savedSecretsMaySurviveWipe)
        assertTrue("the legacy destroyer was tried", h.legacyDestroyerCalls >= 1)
        assertEquals(0, h.targetWriteCalls)
        assertEquals(0, h.legacyReadCalls)
        assertTrue(h.general.booleanValue(legacyCleanupKey) == true)
        assertNull(outcome.initFailure)
        assertSanitizedOutcome(h, outcome, prefs, "legacy cleanup pending")
    }

    @Test
    fun refusedMarkerTrueCommitDoesNotBypassPendingMigration() {
        val h = StartupHarness()
        h.legacyExists = true
        h.legacyEntries = fullEntries()
        h.targetPresent = false
        h.general.refuseDurable = { key, value -> key == markerKey && value }
        h.general.mutateMemoryOnRefusedDurable = true
        h.legacyDestroyResult = { destroyed() }
        h.openStoreProvider = { throw AssertionError("openNewStore must not be called after a refused marker commit") }

        val outcome = h.start()
        val refusedIndex = indexOf(h, "durable:$markerKey=true:refused")
        assertTrue(
            "no marker getBoolean branch read may follow the refused commit: ${h.events}",
            h.events.drop(refusedIndex + 1).none { it == "get:$markerKey" }
        )
        assertEquals("the polluted in-memory marker reads true", true, h.general.booleanValue(markerKey))
        val prefs = h.buildPrefs(outcome)

        assertEquals(0, h.openCalls)
        assertEquals(0, h.legacyDestroyerCalls)
        assertFalse(outcome.store.isHardwareBackedPersistent)
        assertFalse("migration is pending", prefs.isSecureStorageAvailable)
        assertNotNull(outcome.initFailure)
        assertTrue(SecretStartupBridge.initFailureMigrationPending(outcome.initFailure!!))
        assertTrue(prefs.savedSecretsMaySurviveWipe)
        val error = prefs.secureStorageError.orEmpty()
        assertTrue(error.contains(strings[R.string.settings_secret_container_delete_failed_note]))
        assertFalse(error.contains(strings[R.string.settings_secret_container_deleted_note]))
        assertSanitizedOutcome(h, outcome, prefs, "refused marker commit")
    }

    // ---------------------------------------------------------------------------------------
    // (5b) Unreadable marker snapshot with absent or unknown legacy
    // ---------------------------------------------------------------------------------------

    @Test
    fun missingLegacyWithUnreadableMarkerStillOpensNewStore() {
        val h = StartupHarness()
        h.legacyExists = false
        h.general.getBooleanThrows = { key -> key == markerKey }
        h.general.getBooleanFailureMessage = "$rawExceptionMarker zotero_api_key"
        h.openStoreProvider = {
            HealthyStore(
                strings,
                isHardwareBackedPersistent = true,
                isInsideSecureHardware = true,
                isStrongBoxBacked = false
            )
        }

        val outcome = h.start()
        val prefs = h.buildPrefs(outcome)

        assertEquals("TRANSIENT_FAILURE", outcome.migrationStatus?.name)
        assertEquals("the store opens despite the unreadable marker", 1, h.openCalls)
        assertEquals(0, h.legacyReadCalls)
        assertEquals(0, h.legacyDestroyerCalls)
        assertEquals(0, h.newDestroyerCalls)
        assertTrue(outcome.store.isHardwareBackedPersistent)
        assertTrue(outcome.store.isInsideSecureHardware)
        assertFalse(outcome.store.isStrongBoxBacked)
        assertTrue(prefs.isSecureStorageAvailable)
        assertNull("no init failure is reported", outcome.initFailure)
        assertNull("no secure storage error is reported", prefs.secureStorageError)
        assertFalse(prefs.savedSecretsMaySurviveWipe)
        val snapshot = prefs.settingsFlow.value
        assertTrue(snapshot.isSecureStorageAvailable)
        assertTrue(snapshot.isHardwareBackedKeystore)
        assertFalse(snapshot.isStrongBoxBackedKeystore)
        assertSanitizedOutcome(h, outcome, prefs, "missing legacy unreadable marker")
    }

    @Test
    fun unknownLegacyPresenceStaysInMemoryPendingMigration() {
        val h = StartupHarness()
        h.legacyExistsFailure = ProviderException("$rawExceptionMarker zotero_api_key access-token-Abc123-SecretValue")
        h.openStoreProvider = { throw AssertionError("openNewStore must not be called when legacy presence is unknown") }

        val outcome = h.start()
        val prefs = h.buildPrefs(outcome)

        assertEquals("TRANSIENT_FAILURE", outcome.migrationStatus?.name)
        assertEquals(0, h.openCalls)
        assertEquals(0, h.legacyReadCalls)
        assertEquals(0, h.legacyDestroyerCalls)
        assertFalse(outcome.store.isHardwareBackedPersistent)
        assertFalse(prefs.isSecureStorageAvailable)
        assertNotNull(outcome.initFailure)
        assertTrue(
            "an unknown legacy state must keep migration pending",
            SecretStartupBridge.initFailureMigrationPending(outcome.initFailure!!)
        )
        assertTrue("the unknown legacy container may still hold secrets", prefs.savedSecretsMaySurviveWipe)
        val error = prefs.secureStorageError.orEmpty()
        assertTrue(error.contains(strings[R.string.settings_secret_container_delete_failed_note]))
        assertFalse(error.contains(strings[R.string.settings_secret_container_deleted_note]))
        assertSanitizedOutcome(h, outcome, prefs, "unknown legacy presence")
    }

    // ---------------------------------------------------------------------------------------
    // (6) Runtime resilience after startup
    // ---------------------------------------------------------------------------------------

    @Test
    fun runtimeTransientFailureDoesNotDestroyContainerAndReplaysPendingWrite() {
        val disk = FlakyDiskStore(strings)
        val h = StartupHarness()
        h.legacyExists = false
        h.legacyReadFailure = AssertionError("legacy entries must not be read")
        h.openStoreProvider = { disk }

        val outcome = h.start()
        val prefs = h.buildPrefs(outcome)
        disk.disk["zotero_api_key"] = "SAVED-GOOD"
        disk.failure = { ProviderException("keystore daemon restarted") }

        assertNull("transient read returns nothing", prefs.zoteroApiKey)
        prefs.zoteroApiKey = "PARKED-NEW"
        prefs.oneDriveTokenExpiresAt = 99L
        assertEquals("same process sees the parked write", "PARKED-NEW", prefs.zoteroApiKey)
        assertEquals("nothing reached the disk yet", "SAVED-GOOD", disk.disk["zotero_api_key"])
        assertEquals("a transient failure never destroys the container", 0, h.newDestroyerCalls)
        assertFalse(h.general.booleanValue(newWipeKey) == true)

        disk.failure = null
        assertEquals("the parked write is replayed on recovery", "PARKED-NEW", prefs.zoteroApiKey)
        assertEquals("PARKED-NEW", disk.disk["zotero_api_key"])
        assertEquals(99L, disk.diskLongs["onedrive_token_expires_at"])
        assertEquals(0, h.newDestroyerCalls)
        assertNull("the transient diagnostic clears once the store answers", prefs.secureStorageError)
        assertSanitizedOutcome(h, outcome, prefs, "runtime transient")
    }

    @Test
    fun runtimeConfirmedCorruptionDestroysNewContainerAndClearsRecord() {
        val disk = FlakyDiskStore(strings)
        val h = StartupHarness()
        h.legacyExists = false
        h.legacyReadFailure = AssertionError("legacy entries must not be read")
        h.openStoreProvider = { disk }
        h.newDestroyResult = { destroyed() }

        val outcome = h.start()
        val prefs = h.buildPrefs(outcome)
        disk.disk["zotero_api_key"] = "SAVED-KEY"
        disk.failure = {
            SecurityException("Could not decrypt value.", AEADBadTagException("$rawExceptionMarker zotero_api_key"))
        }

        assertNull(prefs.zoteroApiKey)

        assertEquals("confirmed corruption destroys the container", 1, h.newDestroyerCalls)
        assertFalse("the wipe record is cleared after the destruction", h.general.booleanValue(newWipeKey) == true)
        assertFalse(prefs.isSecureStorageAvailable)
        assertFalse("the container is gone", prefs.savedSecretsMaySurviveWipe)
        assertNoSecretMaterial(prefs.secureStorageError, "runtime corruption secureStorageError")
        assertSanitizedOutcome(h, outcome, prefs, "runtime confirmed corruption")
    }

    @Test
    fun runtimeRemoveCredentialsFailureDestroysNewContainerAndClearsRecord() {
        val disk = FlakyDiskStore(strings)
        val h = StartupHarness()
        h.legacyExists = false
        h.legacyReadFailure = AssertionError("legacy entries must not be read")
        h.openStoreProvider = { disk }
        h.newDestroyResult = { destroyed() }

        val outcome = h.start()
        val prefs = h.buildPrefs(outcome)
        prefs.oneDriveAccessToken = "ACTIVE-TOKEN"
        disk.removalFailure = { ProviderException("keystore daemon restarted") }

        val removal = prefs.signOutOneDriveSession()

        assertEquals(
            "the store destroys the container so the signed-out credential cannot come back",
            CredentialRemoval.SAVED_CREDENTIALS_CLEARED,
            removal
        )
        assertEquals("the container is destroyed", 1, h.newDestroyerCalls)
        assertFalse("the wipe record is cleared", h.general.booleanValue(newWipeKey) == true)
        assertFalse(prefs.isSecureStorageAvailable)
        assertFalse(prefs.savedSecretsMaySurviveWipe)
        assertNoSecretMaterial(prefs.secureStorageError, "runtime remove credentials secureStorageError")
        assertSanitizedOutcome(h, outcome, prefs, "runtime remove credentials failure")
    }

    // ---------------------------------------------------------------------------------------
    // (7) StrongBox / TEE diagnostics passthrough and all-false fallback snapshot
    // ---------------------------------------------------------------------------------------

    @Test
    fun strongBoxAndTeeFlagsPropagateToSettingsSnapshot() {
        val key = newAesKey()
        val strongBoxProvider = FakeKeyProvider(key, insideSecureHardware = true, strongBoxBacked = true)
        val strongBoxFile = SecretV2.newSecretContainerFile(tempFolder.newFolder("strongbox"))
        val strongBoxHarness = StartupHarness()
        strongBoxHarness.legacyExists = false
        strongBoxHarness.openStoreProvider = { realStore(strongBoxFile, strongBoxProvider) }
        val strongBoxOutcome = strongBoxHarness.start()
        val strongBoxPrefs = strongBoxHarness.buildPrefs(strongBoxOutcome)
        val strongBoxSnapshot = strongBoxPrefs.settingsFlow.value

        assertTrue(strongBoxSnapshot.isSecureStorageAvailable)
        assertTrue("StrongBox flag must reach the snapshot", strongBoxSnapshot.isHardwareBackedKeystore)
        assertTrue("StrongBox flag must reach the snapshot", strongBoxSnapshot.isStrongBoxBackedKeystore)

        val teeProvider = FakeKeyProvider(key, insideSecureHardware = true, strongBoxBacked = false)
        val teeFile = SecretV2.newSecretContainerFile(tempFolder.newFolder("tee"))
        val teeHarness = StartupHarness()
        teeHarness.legacyExists = false
        teeHarness.openStoreProvider = { realStore(teeFile, teeProvider) }
        val teeOutcome = teeHarness.start()
        val teePrefs = teeHarness.buildPrefs(teeOutcome)
        val teeSnapshot = teePrefs.settingsFlow.value

        assertTrue(teeSnapshot.isSecureStorageAvailable)
        assertTrue("TEE flag must reach the snapshot", teeSnapshot.isHardwareBackedKeystore)
        assertFalse("TEE is not StrongBox", teeSnapshot.isStrongBoxBackedKeystore)
    }

    @Test
    fun memoryFallbackReportsAllHardwareFlagsFalseInSnapshot() {
        val h = StartupHarness()
        h.legacyExists = false
        h.legacyReadFailure = AssertionError("legacy entries must not be read")
        h.openStoreProvider = { throw SecretV2.corruption("$rawExceptionMarker zotero_api_key") }
        h.newDestroyResult = { destroyed() }

        val outcome = h.start()
        val prefs = h.buildPrefs(outcome)
        val snapshot = prefs.settingsFlow.value

        assertFalse(snapshot.isSecureStorageAvailable)
        assertFalse("memory fallback is not hardware-backed", snapshot.isHardwareBackedKeystore)
        assertFalse("memory fallback is not StrongBox-backed", snapshot.isStrongBoxBackedKeystore)
        assertFalse(prefs.isSecureStorageAvailable)
        assertFalse(prefs.isHardwareBackedKeystore)
        assertFalse(prefs.isStrongBoxBackedKeystore)
        assertSanitizedOutcome(h, outcome, prefs, "memory fallback flags")
    }

    // ---------------------------------------------------------------------------------------
    // (8) Sanitized diagnostics across failure paths
    // ---------------------------------------------------------------------------------------

    @Test
    fun diagnosticsNeverLeakSecretKeysValuesOrRawExceptionMessages() {
        val h = StartupHarness()
        h.legacyExists = true
        h.legacyEntries = fullEntries()
        h.legacyReadFailure = ProviderException(
            "$rawExceptionMarker zotero_api_key access-token-Abc123-SecretValue"
        )
        h.openStoreProvider = { throw AssertionError("openNewStore must not be called when migration failed") }
        h.legacyDestroyResult = { survived() }

        val outcome = h.start()
        val prefs = h.buildPrefs(outcome)

        assertFalse("at least one non-fatal record must be captured", h.nonFatals.isEmpty())
        assertSanitizedOutcome(h, outcome, prefs, "diagnostics")
        h.nonFatals.forEach { (label, error) ->
            assertFalse(
                "raw exception text leaked in label '$label': $error",
                label.contains(rawExceptionMarker)
            )
            assertFalse(
                "raw exception text leaked in throwable: $error",
                error.toString().contains(rawExceptionMarker)
            )
        }
        assertNoSecretMaterial(h.general.stringValues.toString(), "general preference values")
        assertNoSecretMaterial(h.general.booleanValues.toString(), "general preference booleans")
    }

    // ---------------------------------------------------------------------------------------
    // (9) Old pending-wipe residue and production migrationPendingFallback state modelling
    // ---------------------------------------------------------------------------------------

    @Test
    fun oldLegacyWipeWithDeletedKeyButRemainingFilesIsCleanedWithoutReadingEntries() {
        val h = StartupHarness()
        h.general.seedBoolean(legacyWipeKey, true)
        h.legacyExists = true
        h.legacyEntries = fullEntries()
        h.legacyReadFailure = UnrecoverableKeyException("Legacy secret master key is missing")
        var destroyAttempts = 0
        h.legacyDestroyResult = {
            destroyAttempts++
            if (destroyAttempts == 1) {
                ContainerDestruction(filesGone = false, keyDeleted = true)
            } else {
                destroyed()
            }
        }
        h.openStoreProvider = { HealthyStore(strings, isHardwareBackedPersistent = true) }

        val outcome = h.start()
        val prefs = h.buildPrefs(outcome)

        assertEquals("NO_LEGACY", outcome.migrationStatus?.name)
        assertEquals("the wiped legacy entries must not be read", 0, h.legacyReadCalls)
        assertEquals("the wipe plus the residual cleanup run", 2, h.legacyDestroyerCalls)
        assertEquals(1, h.openCalls)
        assertNull(outcome.initFailure)
        assertTrue("the launch opens the persistent new store", outcome.store.isHardwareBackedPersistent)
        assertTrue(prefs.isSecureStorageAvailable)
        assertNull(prefs.secureStorageError)
        assertFalse("the old wipe record is cleared", h.general.booleanValue(legacyWipeKey) == true)
        assertFalse("the cleanup record is cleared", h.general.booleanValue(legacyCleanupKey) == true)
        assertFalse(h.general.booleanValue(newWipeKey) == true)
        assertFalse(prefs.savedSecretsMaySurviveWipe)
        assertSanitizedOutcome(h, outcome, prefs, "old wipe residue")
    }

    @Test
    fun migrationPendingFallbackWithAbsentTargetAndUnreadableLegacyReportsNothingPersisted() {
        val h = StartupHarness()
        h.legacyExists = true
        h.legacyEntries = fullEntries()
        h.legacyReadFailure = ProviderException("$rawExceptionMarker zotero_api_key")
        h.legacyReadableOverride = false
        h.targetPresent = false
        h.legacyDestroyResult = { destroyed() }
        h.openStoreProvider = { throw AssertionError("openNewStore must not be called when migration failed") }

        val outcome = h.start()
        val prefs = h.buildPrefs(outcome)

        assertEquals("TRANSIENT_FAILURE", outcome.migrationStatus?.name)
        assertEquals(0, h.openCalls)
        assertNotNull(outcome.initFailure)
        assertTrue(SecretStartupBridge.initFailureMigrationPending(outcome.initFailure!!))
        assertFalse(
            "nothing readable survives when the target is absent and the legacy residue is unreadable",
            prefs.savedSecretsMaySurviveWipe
        )
        assertTrue(prefs.wipeRetryIsRecorded)

        val removal = prefs.signOutOneDriveSession()

        assertEquals(
            "an unreadable legacy residue holds no readable saved credentials",
            CredentialRemoval.NOTHING_PERSISTED,
            removal
        )
        assertTrue("the unreadable legacy residue is still destroyed", h.legacyDestroyerCalls >= 1)
        assertEquals("no active container exists to destroy", 0, h.newDestroyerCalls)
        assertFalse("the cleanup record is cleared after success", h.general.booleanValue(legacyCleanupKey) == true)
        assertFalse(h.general.booleanValue(legacyWipeKey) == true)
        assertFalse(h.general.booleanValue(newWipeKey) == true)
        assertFalse(prefs.savedSecretsMaySurviveWipe)
        assertSanitizedOutcome(h, outcome, prefs, "unreadable legacy fallback")
    }

    // Regression boundary: with a readable active target the outcome stays CLEARED on both the
    // previous and the corrected state model; only the active container destruction is real.
    @Test
    fun migrationPendingFallbackWithReadableTargetStillReportsClearedAfterDestroyingActiveContainer() {
        val h = StartupHarness()
        h.legacyExists = true
        h.legacyEntries = fullEntries()
        h.legacyReadFailure = ProviderException("$rawExceptionMarker onedrive_access_token")
        h.legacyReadableOverride = false
        h.targetPresent = true
        h.targetStored = mapOf("zotero_api_key" to SecretEntry.Text("active-target-value"))
        h.legacyDestroyResult = { destroyed() }
        h.openStoreProvider = { throw AssertionError("openNewStore must not be called when migration failed") }

        val outcome = h.start()
        val prefs = h.buildPrefs(outcome)

        assertEquals("TRANSIENT_FAILURE", outcome.migrationStatus?.name)
        assertEquals(0, h.openCalls)
        assertNotNull(outcome.initFailure)
        assertTrue(SecretStartupBridge.initFailureMigrationPending(outcome.initFailure!!))

        val removal = prefs.signOutOneDriveSession()

        assertEquals(
            "an active container may hold readable credentials, so its destruction clears saved credentials",
            CredentialRemoval.SAVED_CREDENTIALS_CLEARED,
            removal
        )
        assertEquals("the active container is destroyed once", 1, h.newDestroyerCalls)
        assertTrue("the unreadable legacy residue is destroyed", h.legacyDestroyerCalls >= 1)
        assertFalse(h.general.booleanValue(legacyCleanupKey) == true)
        assertFalse(h.general.booleanValue(newWipeKey) == true)
        assertFalse(prefs.savedSecretsMaySurviveWipe)
        assertSanitizedOutcome(h, outcome, prefs, "readable target fallback")
    }

    @Test
    fun migrationPendingFallbackTreatsTargetProbeErrorAsReadableActiveContainer() {
        val root = tempFolder.newFolder("startup_target_probe_error")
        val blocker = File(root, "blocker").apply { writeText("not a directory") }
        val blockedContainer = File(blocker, NEW_SECRET_CONTAINER_FILE_NAME)
        assertFalse(
            "precondition: Files.exists hides the stat error as absent",
            Files.exists(blockedContainer.toPath(), LinkOption.NOFOLLOW_LINKS)
        )
        val migrationTarget = KeystoreSecretMigrationTarget(
            storage = AtomicFileContainerStorage(blockedContainer),
            keyProvider = object : SecretKeyProvider {
                override fun loadOrCreateKey(): SecretKey =
                    throw AssertionError("a target probe must not load or create a key")

                override fun deleteKey(): Boolean = true

                override fun containsKey(): Boolean = false

                override fun hardwareStatus(): SecretKeyHardwareStatus =
                    SecretKeyHardwareStatus(insideSecureHardware = false, strongBoxBacked = false)
            }
        )
        val events = mutableListOf<String>()
        val general = RecordingGeneralStore(events)
        val legacyReader = SecretMigrationBridge.legacyReaderProxy(
            exists = { true },
            readKnownEntries = { throw ProviderException("transient legacy read failure") },
            artifactsPresent = { false },
            readableArtifactsPresent = { false }
        ) as LegacySecretContainerReader
        var newDestroyerCalls = 0
        val startup = SecretStartupBridge.createStartup(
            strings = strings,
            generalStore = general,
            legacyReader = legacyReader,
            migrationTarget = migrationTarget,
            legacyDestroyer = { destroyed() },
            newDestroyer = {
                newDestroyerCalls++
                destroyed()
            },
            resetNewContainerFiles = { throw AssertionError("reset must not run when migration failed") },
            openNewStore = { throw AssertionError("openNewStore must not be called when migration failed") },
            legacyArtifactsPresent = { false },
            delaysMs = emptyList(),
            sleep = {},
            recordNonFatal = { _, _ -> }
        )

        val outcome = StartupOutcome(SecretStartupBridge.start(startup))
        val failure = outcome.initFailure as AppPreferences.StoreInitFailure
        val prefs = AppPreferences(
            secretStore = outcome.store,
            generalStore = general,
            secureStorageError = outcome.error,
            initFailure = failure
        )

        assertEquals("TRANSIENT_FAILURE", outcome.migrationStatus?.name)
        assertTrue(SecretStartupBridge.initFailureMigrationPending(outcome.initFailure!!))
        assertTrue(
            "a target probe error must not be mistaken for an absent active container",
            prefs.savedSecretsMaySurviveWipe
        )

        val removal = prefs.signOutOneDriveSession()

        assertEquals(
            "destroying the possibly readable active container clears saved credentials",
            CredentialRemoval.SAVED_CREDENTIALS_CLEARED,
            removal
        )
        assertEquals("the active container destruction is attempted once", 1, newDestroyerCalls)
        assertFalse(prefs.savedSecretsMaySurviveWipe)
    }
}
