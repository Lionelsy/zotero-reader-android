package io.github.lionelsy.zoteroreader.data.prefs

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.onedrive.OneDriveAuthManager
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.ThemeMode
import io.github.lionelsy.zoteroreader.domain.translation.TranslationFormatPreference
import io.github.lionelsy.zoteroreader.domain.reading.PdfPaperTint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.AEADBadTagException

/**
 * Behaviour tests for the cached non-secret snapshot summary fast path in [AppPreferences].
 *
 * The fakes count secret-store reads/writes and hardware-status probes, and inject deterministic
 * races with latches. No source text is inspected; the summary structure guard uses reflection.
 */
class AppPreferencesSnapshotFastPathTest {

    private val strings = ResourceFileAppStrings()

    private class CountingSecretStore(
        override val strings: AppStrings
    ) : SecretStore, BatchSecretReader {
        private val stringValues = ConcurrentHashMap<String, String>()
        private val longValues = ConcurrentHashMap<String, Long>()

        private val readBatchCounter = AtomicInteger(0)
        private val getStringCounter = AtomicInteger(0)
        private val getLongCounter = AtomicInteger(0)
        private val putStringCounter = AtomicInteger(0)
        private val putStringKeyCounters = ConcurrentHashMap<String, AtomicInteger>()
        private val putLongCounter = AtomicInteger(0)
        private val removeKeysCounter = AtomicInteger(0)
        private val clearAllCounter = AtomicInteger(0)
        private val hardwareStatusCounter = AtomicInteger(0)

        val readBatchCalls: Int get() = readBatchCounter.get()
        val getStringCalls: Int get() = getStringCounter.get()
        val getLongCalls: Int get() = getLongCounter.get()
        val putStringCalls: Int get() = putStringCounter.get()
        fun putStringCallsFor(key: String): Int = putStringKeyCounters[key]?.get() ?: 0
        val putLongCalls: Int get() = putLongCounter.get()
        val removeKeysCalls: Int get() = removeKeysCounter.get()
        val clearAllCalls: Int get() = clearAllCounter.get()
        val hardwareStatusReads: Int get() = hardwareStatusCounter.get()
        val secretWrites: Int
            get() = putStringCalls + putLongCalls + removeKeysCalls + clearAllCalls

        @Volatile var persistentBacked = true
        @Volatile var secureHardware = true
        @Volatile var strongBoxBacked = false
        @Volatile var failIo = false
        @Volatile var corruptKey: String? = null
        @Volatile var hardwareGetHook: (() -> Unit)? = null

        override val isHardwareBackedPersistent: Boolean get() = persistentBacked

        override val isInsideSecureHardware: Boolean
            get() {
                hardwareStatusCounter.incrementAndGet()
                hardwareGetHook?.invoke()
                return secureHardware
            }

        override val isStrongBoxBacked: Boolean
            get() {
                hardwareStatusCounter.incrementAndGet()
                return strongBoxBacked
            }

        fun seed(
            apiKey: String? = null,
            accessToken: String? = null,
            refreshToken: String? = null,
            email: String? = null,
            displayName: String? = null
        ) {
            apiKey?.let { stringValues[AppPreferences.SECRET_ZOTERO_API_KEY] = it }
            accessToken?.let { stringValues[AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN] = it }
            refreshToken?.let { stringValues[AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN] = it }
            email?.let { stringValues[AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL] = it }
            displayName?.let { stringValues[AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME] = it }
        }

        fun putSecureString(key: String, value: String) {
            stringValues[key] = value
        }

        fun resetCounts() {
            readBatchCounter.set(0)
            getStringCounter.set(0)
            getLongCounter.set(0)
            putStringCounter.set(0)
            putStringKeyCounters.clear()
            putLongCounter.set(0)
            removeKeysCounter.set(0)
            clearAllCounter.set(0)
            hardwareStatusCounter.set(0)
        }

        override fun getString(key: String): String? {
            getStringCounter.incrementAndGet()
            if (failIo) throw IOException("secret store unavailable")
            if (key == corruptKey) throw AEADBadTagException("corrupt secret container")
            return stringValues[key]
        }

        override fun putString(key: String, value: String?) {
            putStringCounter.incrementAndGet()
            putStringKeyCounters.getOrPut(key) { AtomicInteger(0) }.incrementAndGet()
            if (failIo) throw IOException("secret store unavailable")
            if (value == null) stringValues.remove(key) else stringValues[key] = value
        }

        override fun getLong(key: String, defaultValue: Long): Long {
            getLongCounter.incrementAndGet()
            if (failIo) throw IOException("secret store unavailable")
            return longValues[key] ?: defaultValue
        }

        override fun putLong(key: String, value: Long) {
            putLongCounter.incrementAndGet()
            if (failIo) throw IOException("secret store unavailable")
            longValues[key] = value
        }

        override fun removeKeys(vararg keys: String) {
            removeKeysCounter.incrementAndGet()
            if (failIo) throw IOException("secret store unavailable")
            keys.forEach {
                stringValues.remove(it)
                longValues.remove(it)
            }
        }

        override fun clearAll() {
            clearAllCounter.incrementAndGet()
            if (failIo) throw IOException("secret store unavailable")
            stringValues.clear()
            longValues.clear()
        }

        override fun readBatch(request: SecretBatchRequest): SecretBatchResult {
            readBatchCounter.incrementAndGet()
            if (failIo) throw IOException("secret store unavailable")
            val values = LinkedHashMap<String, SecretBatchValue>()
            request.stringKeys.forEach { key ->
                values[key] = SecretBatchValue.Text(stringValues[key])
            }
            request.longKeys.forEach { key ->
                values[key] = SecretBatchValue.Number(
                    longValues[key] ?: request.longDefaults[key] ?: 0L
                )
            }
            return SecretBatchResult(values)
        }
    }

    /** Delegates to [InMemoryGeneralPrefsStore] and blocks one target thread on one key. */
    private class BlockingGeneralPrefsStore(
        private val delegate: GeneralPrefsStore = InMemoryGeneralPrefsStore()
    ) : GeneralPrefsStore by delegate {
        @Volatile var blockTargetThread: Thread? = null
        @Volatile var blockKey: String? = null
        @Volatile var blockEntered: CountDownLatch? = null
        @Volatile var blockRelease: CountDownLatch? = null

        private fun awaitIfTarget(key: String) {
            if (key == blockKey && Thread.currentThread() === blockTargetThread) {
                blockEntered?.countDown()
                blockRelease?.await(5, TimeUnit.SECONDS)
            }
        }

        override fun getString(key: String): String? {
            awaitIfTarget(key)
            return delegate.getString(key)
        }

        override fun getLong(key: String, defaultValue: Long): Long {
            awaitIfTarget(key)
            return delegate.getLong(key, defaultValue)
        }

        override fun getBoolean(key: String, defaultValue: Boolean): Boolean {
            awaitIfTarget(key)
            return delegate.getBoolean(key, defaultValue)
        }
    }

    private fun cachedSummary(prefs: AppPreferences): SecretSnapshotSummary? {
        val field = AppPreferences::class.java.getDeclaredField("cachedSecretSummary")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val reference = field.get(prefs) as AtomicReference<SecretSnapshotSummary?>
        return reference.get()
    }

    /**
     * Reproduces the late revision bump of a secret mutation that finished its store operation
     * before a runtime downgrade but executed the `mutateSecrets` bump afterwards. No publishing
     * setter follows such a mutation (for example PKCE/OAuth bookkeeping).
     */
    private fun bumpSecretRevision(prefs: AppPreferences) {
        val field = AppPreferences::class.java.getDeclaredField("secretRevisionCounter")
        field.isAccessible = true
        (field.get(prefs) as AtomicLong).incrementAndGet()
    }

    private fun assertNoSecretReads(store: CountingSecretStore) {
        assertEquals("readBatch calls", 0, store.readBatchCalls)
        assertEquals("getString calls", 0, store.getStringCalls)
        assertEquals("getLong calls", 0, store.getLongCalls)
        assertEquals("hardware status probes", 0, store.hardwareStatusReads)
        assertEquals("secret writes", 0, store.secretWrites)
    }

    private fun assertPublishReadsAtMostOneBatch(
        store: CountingSecretStore,
        block: () -> Unit
    ) {
        val batchBefore = store.readBatchCalls
        val getStringBefore = store.getStringCalls
        val getLongBefore = store.getLongCalls
        block()
        assertTrue(
            "a secret publish may read at most one batch, read ${store.readBatchCalls - batchBefore}",
            store.readBatchCalls - batchBefore <= 1
        )
        assertEquals(
            "a batch reader must not fall back to per-key string reads",
            getStringBefore,
            store.getStringCalls
        )
        assertEquals(
            "a batch reader must not fall back to per-key long reads",
            getLongBefore,
            store.getLongCalls
        )
    }

    // ---------------------------------------------------------------------------------------
    // (a) Non-sensitive writes never read the secret store
    // ---------------------------------------------------------------------------------------

    @Test
    fun nonSensitiveWritesUseOnlyCachedSummaryAndPublishImmediately() {
        val store = CountingSecretStore(strings).apply {
            seed(
                apiKey = "zotero-key-1234",
                accessToken = "access-token",
                refreshToken = "refresh-token",
                email = "user@example.test",
                displayName = "Test User"
            )
            secureHardware = true
            strongBoxBacked = true
        }
        val prefs = AppPreferences.createForTesting(secretStore = store, strings = strings)
        val initial = prefs.settingsFlow.value
        assertTrue(initial.hasZoteroApiKey)
        assertEquals("••••••1234", initial.maskedZoteroApiKey)
        assertTrue(initial.hasOneDriveToken)
        assertEquals("user@example.test", initial.oneDriveAccountEmail)
        assertEquals("Test User", initial.oneDriveAccountDisplayName)
        assertTrue(initial.isHardwareBackedKeystore)
        assertTrue(initial.isStrongBoxBackedKeystore)

        store.resetCounts()

        fun assertStableSecretFields() {
            val snapshot = prefs.settingsFlow.value
            assertTrue(snapshot.hasZoteroApiKey)
            assertEquals("••••••1234", snapshot.maskedZoteroApiKey)
            assertTrue(snapshot.hasOneDriveToken)
            assertEquals("user@example.test", snapshot.oneDriveAccountEmail)
            assertEquals("Test User", snapshot.oneDriveAccountDisplayName)
            assertTrue(snapshot.isHardwareBackedKeystore)
            assertTrue(snapshot.isStrongBoxBackedKeystore)
            assertTrue(snapshot.isSecureStorageAvailable)
        }

        fun writeAndAssertNoReads(block: () -> Unit) {
            block()
            assertNoSecretReads(store)
            assertStableSecretFields()
        }

        writeAndAssertNoReads { prefs.pdfPaperTint = PdfPaperTint.SOFT_GRAY }
        assertEquals(PdfPaperTint.SOFT_GRAY, prefs.settingsFlow.value.pdfPaperTint)
        assertFalse(prefs.settingsFlow.value.pdfNightInvert)
        assertEquals(PdfPaperTint.SOFT_GRAY, prefs.settingsFlow.value.pdfLastLightPaperTint)

        writeAndAssertNoReads { prefs.pdfNightInvert = true }
        assertTrue(prefs.settingsFlow.value.pdfNightInvert)
        assertEquals(PdfPaperTint.NIGHT, prefs.settingsFlow.value.pdfPaperTint)
        assertEquals(PdfPaperTint.SOFT_GRAY, prefs.settingsFlow.value.pdfLastLightPaperTint)

        writeAndAssertNoReads { prefs.pdfNightInvert = false }
        assertFalse(prefs.settingsFlow.value.pdfNightInvert)
        assertEquals(PdfPaperTint.SOFT_GRAY, prefs.settingsFlow.value.pdfPaperTint)

        writeAndAssertNoReads { prefs.pdfKeepScreenOn = true }
        assertTrue(prefs.settingsFlow.value.pdfKeepScreenOn)

        writeAndAssertNoReads { prefs.pdfSmartFitEnabled = false }
        assertFalse(prefs.settingsFlow.value.pdfSmartFitEnabled)

        writeAndAssertNoReads { prefs.showAutoTags = true }
        assertTrue(prefs.settingsFlow.value.showAutoTags)

        writeAndAssertNoReads { prefs.themeMode = ThemeMode.DARK }
        assertEquals(ThemeMode.DARK, prefs.settingsFlow.value.themeMode)

        writeAndAssertNoReads { prefs.cacheLimitBytes = 512L * 1024L * 1024L }
        assertEquals(512L * 1024L * 1024L, prefs.settingsFlow.value.cacheLimitBytes)

        writeAndAssertNoReads { prefs.autoSyncEnabled = true }
        assertTrue(prefs.settingsFlow.value.autoSyncEnabled)

        writeAndAssertNoReads {
            prefs.translationPdfFormatPreference = TranslationFormatPreference.DUAL_FIRST
        }
        assertEquals(
            TranslationFormatPreference.DUAL_FIRST,
            prefs.settingsFlow.value.translationPdfFormatPreference
        )

        writeAndAssertNoReads { prefs.restoreLegacyNightInvert(true) }
        assertTrue(prefs.settingsFlow.value.pdfNightInvert)
        assertEquals(PdfPaperTint.NIGHT, prefs.settingsFlow.value.pdfPaperTint)

        writeAndAssertNoReads { prefs.restoreLegacyNightInvert(false) }
        assertFalse(prefs.settingsFlow.value.pdfNightInvert)
        assertEquals(PdfPaperTint.SOFT_GRAY, prefs.settingsFlow.value.pdfPaperTint)

        writeAndAssertNoReads { prefs.zoteroUserId = "42" }
        assertEquals("42", prefs.settingsFlow.value.zoteroUserId)

        writeAndAssertNoReads { prefs.zoteroUsername = "Ada" }
        assertEquals("Ada", prefs.settingsFlow.value.zoteroUsername)

        writeAndAssertNoReads { prefs.zoteroReadOnlyVerified = true }
        assertTrue(prefs.settingsFlow.value.zoteroReadOnlyVerified)

        writeAndAssertNoReads { prefs.oneDriveClientId = "client-123" }
        assertEquals("client-123", prefs.settingsFlow.value.oneDriveClientId)

        writeAndAssertNoReads { prefs.oneDriveBasePath = "Custom/Zotero" }
        assertEquals("Custom/Zotero", prefs.settingsFlow.value.oneDriveBasePath)

        writeAndAssertNoReads { prefs.localStorageMirrorPath = "content://mirror" }
        assertEquals("content://mirror", prefs.settingsFlow.value.localStorageMirrorPath)
    }

    // ---------------------------------------------------------------------------------------
    // (b) Secret changes and clears refresh the snapshot and stay cached afterwards
    // ---------------------------------------------------------------------------------------

    @Test
    fun secretChangesAndClearsRefreshSnapshotWithAtMostOneExtraBatchPerPublish() {
        val store = CountingSecretStore(strings)
        val prefs = AppPreferences.createForTesting(secretStore = store, strings = strings)
        store.resetCounts()

        assertPublishReadsAtMostOneBatch(store) { prefs.zoteroApiKey = "new-key-9999" }
        assertTrue(prefs.settingsFlow.value.hasZoteroApiKey)
        assertEquals("••••••9999", prefs.settingsFlow.value.maskedZoteroApiKey)

        store.resetCounts()
        prefs.showAutoTags = true
        assertTrue(prefs.settingsFlow.value.showAutoTags)
        assertNoSecretReads(store)

        assertPublishReadsAtMostOneBatch(store) {
            prefs.oneDriveAccessToken = "access-token-1"
        }
        assertTrue(prefs.settingsFlow.value.hasOneDriveToken)

        assertPublishReadsAtMostOneBatch(store) {
            prefs.oneDriveRefreshToken = "refresh-token-1"
        }
        assertTrue(prefs.settingsFlow.value.hasOneDriveToken)

        assertPublishReadsAtMostOneBatch(store) {
            prefs.oneDriveAccountEmail = "user@example.test"
        }
        assertEquals("user@example.test", prefs.settingsFlow.value.oneDriveAccountEmail)

        assertPublishReadsAtMostOneBatch(store) {
            prefs.oneDriveAccountDisplayName = "Ada"
        }
        assertEquals("Ada", prefs.settingsFlow.value.oneDriveAccountDisplayName)

        assertPublishReadsAtMostOneBatch(store) { prefs.clearZoteroCredentials() }
        assertFalse(prefs.settingsFlow.value.hasZoteroApiKey)
        assertEquals("", prefs.settingsFlow.value.maskedZoteroApiKey)
        assertNull(prefs.settingsFlow.value.zoteroUserId)

        assertPublishReadsAtMostOneBatch(store) {
            prefs.oneDriveAccessToken = "access-token-2"
        }
        assertPublishReadsAtMostOneBatch(store) {
            prefs.oneDriveRefreshToken = "refresh-token-2"
        }
        assertPublishReadsAtMostOneBatch(store) {
            prefs.oneDriveAccountEmail = "again@example.test"
        }
        assertPublishReadsAtMostOneBatch(store) {
            prefs.oneDriveAccountDisplayName = "Again"
        }
        val scopePutStringBefore = store.putStringCallsFor(AppPreferences.SECRET_ONEDRIVE_SCOPE_STATUS)
        assertPublishReadsAtMostOneBatch(store) {
            prefs.oneDriveScopeStatus = OneDriveScopeStatus.VERIFIED_READ_ONLY
        }
        assertEquals(
            "the scope setter writes the secret scope key exactly once",
            scopePutStringBefore + 1,
            store.putStringCallsFor(AppPreferences.SECRET_ONEDRIVE_SCOPE_STATUS)
        )
        assertEquals(
            OneDriveScopeStatus.VERIFIED_READ_ONLY,
            prefs.settingsFlow.value.oneDriveScopeStatus
        )
        assertPublishReadsAtMostOneBatch(store) { prefs.clearOneDriveSession() }
        assertFalse(prefs.settingsFlow.value.hasOneDriveToken)
        assertNull(prefs.settingsFlow.value.oneDriveAccountEmail)
        assertNull(prefs.settingsFlow.value.oneDriveAccountDisplayName)
        assertEquals(OneDriveScopeStatus.UNVERIFIED, prefs.settingsFlow.value.oneDriveScopeStatus)

        assertPublishReadsAtMostOneBatch(store) {
            prefs.oneDriveAccessToken = "access-token-3"
        }
        assertPublishReadsAtMostOneBatch(store) {
            prefs.oneDriveRefreshToken = "refresh-token-3"
        }
        assertPublishReadsAtMostOneBatch(store) {
            prefs.oneDriveAccountEmail = "third@example.test"
        }
        assertPublishReadsAtMostOneBatch(store) {
            prefs.oneDriveAccountDisplayName = "Third"
        }
        assertPublishReadsAtMostOneBatch(store) { prefs.signOutOneDriveSession() }
        assertFalse(prefs.settingsFlow.value.hasOneDriveToken)
        assertNull(prefs.settingsFlow.value.oneDriveAccountEmail)
        assertNull(prefs.settingsFlow.value.oneDriveAccountDisplayName)

        assertPublishReadsAtMostOneBatch(store) { prefs.zoteroApiKey = "key-again-8888" }
        assertPublishReadsAtMostOneBatch(store) {
            prefs.oneDriveAccessToken = "access-token-4"
        }
        assertPublishReadsAtMostOneBatch(store) {
            prefs.oneDriveRefreshToken = "refresh-token-4"
        }
        assertPublishReadsAtMostOneBatch(store) {
            prefs.oneDriveAccountEmail = "fourth@example.test"
        }
        assertPublishReadsAtMostOneBatch(store) {
            prefs.oneDriveAccountDisplayName = "Fourth"
        }
        assertPublishReadsAtMostOneBatch(store) { prefs.zoteroUserId = "42" }
        assertPublishReadsAtMostOneBatch(store) { prefs.clearAllSecrets() }
        val cleared = prefs.settingsFlow.value
        assertFalse(cleared.hasZoteroApiKey)
        assertFalse(cleared.hasOneDriveToken)
        assertNull(cleared.zoteroUserId)
        assertNull(cleared.oneDriveAccountEmail)
        assertNull(cleared.oneDriveAccountDisplayName)

        store.resetCounts()
        prefs.themeMode = ThemeMode.DARK
        prefs.showAutoTags = false
        prefs.cacheLimitBytes = 300L * 1024L * 1024L
        assertEquals(ThemeMode.DARK, prefs.settingsFlow.value.themeMode)
        assertFalse(prefs.settingsFlow.value.showAutoTags)
        assertEquals(300L * 1024L * 1024L, prefs.settingsFlow.value.cacheLimitBytes)
        assertNoSecretReads(store)
    }

    // ---------------------------------------------------------------------------------------
    // Live availability and transient error text still follow the snapshot
    // ---------------------------------------------------------------------------------------

    @Test
    fun liveStorageStatusAndTransientErrorRefreshWithoutSecretReads() {
        val store = CountingSecretStore(strings).apply {
            seed(apiKey = "zotero-key-1234", accessToken = "access-token")
        }
        val prefs = AppPreferences.createForTesting(secretStore = store, strings = strings)
        store.resetCounts()

        store.failIo = true
        assertNull(prefs.oneDrivePkceCodeVerifier)
        val expectedError = strings.format(
            R.string.settings_secret_temporarily_unavailable,
            IOException::class.java.simpleName
        )

        store.resetCounts()
        prefs.showAutoTags = true
        assertTrue(prefs.settingsFlow.value.showAutoTags)
        val transient = prefs.settingsFlow.value
        assertTrue(transient.isSecureStorageAvailable)
        assertNotNull(transient.secureStorageError)
        assertTrue(
            "live transient error must reach the snapshot without a secret read: ${transient.secureStorageError}",
            transient.secureStorageError.orEmpty().contains(expectedError)
        )
        assertNoSecretReads(store)

        store.persistentBacked = false
        prefs.themeMode = ThemeMode.DARK
        val unavailable = prefs.settingsFlow.value
        assertEquals(ThemeMode.DARK, unavailable.themeMode)
        assertFalse(
            "live storage availability must update without a secret read",
            unavailable.isSecureStorageAvailable
        )
        assertTrue(unavailable.secureStorageError.orEmpty().contains(expectedError))
        assertNoSecretReads(store)
        store.failIo = false
    }

    // ---------------------------------------------------------------------------------------
    // (c) Runtime downgrade refreshes the snapshot and later writes stay memory-only
    // ---------------------------------------------------------------------------------------

    @Test
    fun downgradeFromGetterPublishesSummaryAndLaterNonSensitiveWritesStayMemoryOnly() {
        val store = CountingSecretStore(strings).apply {
            seed(
                apiKey = "zotero-key-1234",
                accessToken = "access-token",
                refreshToken = "refresh-token",
                email = "user@example.test",
                displayName = "Test User"
            )
            secureHardware = true
            strongBoxBacked = true
        }
        val prefs = AppPreferences.createForTesting(secretStore = store, strings = strings)
        store.resetCounts()
        store.corruptKey = AppPreferences.SECRET_ONEDRIVE_PKCE_VERIFIER

        assertNull(prefs.oneDrivePkceCodeVerifier)
        val degraded = prefs.settingsFlow.value
        assertFalse(degraded.isSecureStorageAvailable)
        assertFalse(degraded.isHardwareBackedKeystore)
        assertFalse(degraded.isStrongBoxBackedKeystore)
        assertFalse(degraded.hasZoteroApiKey)
        assertFalse(degraded.hasOneDriveToken)
        assertNull(degraded.oneDriveAccountEmail)
        assertNull(degraded.oneDriveAccountDisplayName)
        assertTrue(
            "runtime fallback error must be visible: ${degraded.secureStorageError}",
            degraded.secureStorageError.orEmpty().contains(
                strings.format(
                    R.string.settings_secret_runtime_fallback,
                    AEADBadTagException::class.java.simpleName
                )
            )
        )

        store.resetCounts()
        prefs.themeMode = ThemeMode.DARK
        assertEquals(ThemeMode.DARK, prefs.settingsFlow.value.themeMode)
        assertFalse(prefs.settingsFlow.value.isSecureStorageAvailable)
        prefs.showAutoTags = true
        assertTrue(prefs.settingsFlow.value.showAutoTags)
        assertNoSecretReads(store)
    }

    // ---------------------------------------------------------------------------------------
    // (d) Concurrent downgrade vs non-sensitive writes
    // ---------------------------------------------------------------------------------------

    @Test
    fun downgradeSnapshotBlockedInReadSnapshotCannotOverwriteNewerNonSensitiveWrite() {
        val store = CountingSecretStore(strings).apply {
            seed(
                apiKey = "zotero-key-1234",
                accessToken = "access-token",
                refreshToken = "refresh-token",
                email = "user@example.test",
                displayName = "Test User"
            )
        }
        val blockingStore = BlockingGeneralPrefsStore()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        blockingStore.blockKey = AppPreferences.KEY_PDF_KEEP_SCREEN_ON
        blockingStore.blockEntered = entered
        blockingStore.blockRelease = release
        val prefs = AppPreferences.createForTesting(
            secretStore = store,
            generalStore = blockingStore,
            strings = strings
        )
        store.resetCounts()
        store.corruptKey = AppPreferences.SECRET_ONEDRIVE_PKCE_VERIFIER

        val downgradeThread = Thread { prefs.oneDrivePkceCodeVerifier }
        blockingStore.blockTargetThread = downgradeThread
        downgradeThread.start()
        try {
            assertTrue("downgrade snapshot build must block in readSnapshot", entered.await(5, TimeUnit.SECONDS))

            prefs.autoSyncEnabled = true
            val afterWrite = prefs.settingsFlow.value
            assertTrue(afterWrite.autoSyncEnabled)
            assertFalse(afterWrite.isSecureStorageAvailable)
            assertFalse(afterWrite.hasZoteroApiKey)
            assertFalse(afterWrite.hasOneDriveToken)
            assertNull(afterWrite.oneDriveAccountEmail)
            assertNull(afterWrite.oneDriveAccountDisplayName)
        } finally {
            release.countDown()
        }
        downgradeThread.join(5_000)
        assertFalse("downgrade thread must finish", downgradeThread.isAlive)

        val finalSnapshot = prefs.settingsFlow.value
        assertTrue("newer non-sensitive write must win", finalSnapshot.autoSyncEnabled)
        assertFalse(finalSnapshot.isSecureStorageAvailable)
        assertFalse(finalSnapshot.hasZoteroApiKey)
        assertFalse(finalSnapshot.hasOneDriveToken)
        assertNull(finalSnapshot.oneDriveAccountEmail)
        assertNull(finalSnapshot.oneDriveAccountDisplayName)

        store.resetCounts()
        prefs.showAutoTags = true
        assertTrue(prefs.settingsFlow.value.showAutoTags)
        assertTrue(prefs.settingsFlow.value.autoSyncEnabled)
        assertNoSecretReads(store)
    }

    @Test
    fun fastPathOldSummaryBlockedBeforePublishCannotOverwriteDowngradedSnapshot() {
        val store = CountingSecretStore(strings).apply {
            seed(
                apiKey = "zotero-key-1234",
                accessToken = "access-token",
                refreshToken = "refresh-token",
                email = "user@example.test",
                displayName = "Test User"
            )
        }
        val blockingStore = BlockingGeneralPrefsStore()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        blockingStore.blockKey = AppPreferences.KEY_THEME_MODE
        blockingStore.blockEntered = entered
        blockingStore.blockRelease = release
        val prefs = AppPreferences.createForTesting(
            secretStore = store,
            generalStore = blockingStore,
            strings = strings
        )
        store.resetCounts()
        store.corruptKey = AppPreferences.SECRET_ONEDRIVE_PKCE_VERIFIER

        val fastPathThread = Thread { prefs.showAutoTags = true }
        blockingStore.blockTargetThread = fastPathThread
        fastPathThread.start()
        try {
            assertTrue("fast-path snapshot build must block in readSnapshot", entered.await(5, TimeUnit.SECONDS))

            assertNull(prefs.oneDrivePkceCodeVerifier)
            val downgraded = prefs.settingsFlow.value
            assertFalse(downgraded.isSecureStorageAvailable)
            assertFalse(downgraded.hasZoteroApiKey)
            assertFalse(downgraded.hasOneDriveToken)
            assertNull(downgraded.oneDriveAccountEmail)
            assertNull(downgraded.oneDriveAccountDisplayName)
        } finally {
            release.countDown()
        }
        fastPathThread.join(5_000)
        assertFalse("fast-path thread must finish", fastPathThread.isAlive)

        val finalSnapshot = prefs.settingsFlow.value
        assertFalse("downgraded state must not be overwritten by the old summary", finalSnapshot.isSecureStorageAvailable)
        assertFalse(finalSnapshot.hasZoteroApiKey)
        assertFalse(finalSnapshot.hasOneDriveToken)
        assertNull(finalSnapshot.oneDriveAccountEmail)
        assertNull(finalSnapshot.oneDriveAccountDisplayName)
        assertTrue("the non-sensitive write must not be lost", finalSnapshot.showAutoTags)

        store.resetCounts()
        prefs.themeMode = ThemeMode.DARK
        assertEquals(ThemeMode.DARK, prefs.settingsFlow.value.themeMode)
        assertFalse(prefs.settingsFlow.value.isSecureStorageAvailable)
        assertNoSecretReads(store)
    }

    @Test
    fun slowPathOldSummaryCannotOverwriteDowngradeSummary() {
        val store = CountingSecretStore(strings).apply {
            seed(apiKey = "zotero-key-1234")
        }
        val prefs = AppPreferences.createForTesting(secretStore = store, strings = strings)
        prefs.clearTransientPkceState()

        val slowBuildEntered = CountDownLatch(1)
        val allowSlowBuild = CountDownLatch(1)
        val slowThread = AtomicReference<Thread?>()
        store.hardwareGetHook = {
            if (Thread.currentThread() === slowThread.get()) {
                slowBuildEntered.countDown()
                allowSlowBuild.await(5, TimeUnit.SECONDS)
            }
        }

        val slowThreadHandle = Thread {
            slowThread.set(Thread.currentThread())
            prefs.showAutoTags = true
        }
        slowThreadHandle.start()
        try {
            assertTrue("slow-path summary build must block on hardware status", slowBuildEntered.await(5, TimeUnit.SECONDS))

            store.corruptKey = AppPreferences.SECRET_ONEDRIVE_PKCE_VERIFIER
            assertNull(prefs.oneDrivePkceCodeVerifier)

            prefs.themeMode = ThemeMode.DARK
            assertEquals(ThemeMode.DARK, prefs.settingsFlow.value.themeMode)
            assertFalse(prefs.settingsFlow.value.isSecureStorageAvailable)
        } finally {
            allowSlowBuild.countDown()
        }
        slowThreadHandle.join(5_000)
        assertFalse("slow-path thread must finish", slowThreadHandle.isAlive)
        store.hardwareGetHook = null

        val cached = cachedSummary(prefs)
        assertNotNull("the complete downgrade summary must be cached", cached)
        assertEquals(2L, cached!!.credentialRevision)
        assertFalse("the older summary must not overwrite the downgrade summary", cached.hasZoteroApiKey)

        val finalSnapshot = prefs.settingsFlow.value
        assertFalse(finalSnapshot.isSecureStorageAvailable)
        assertFalse(finalSnapshot.hasZoteroApiKey)
        assertFalse(finalSnapshot.hasOneDriveToken)
        assertNull(finalSnapshot.oneDriveAccountEmail)
        assertNull(finalSnapshot.oneDriveAccountDisplayName)
        assertEquals(ThemeMode.DARK, finalSnapshot.themeMode)
        assertTrue(finalSnapshot.showAutoTags)
    }

    @Test
    fun downgradeSnapshotIsPublishedWhenALateSecretRevisionBumpHasNoPublisher() {
        val store = CountingSecretStore(strings).apply {
            seed(
                apiKey = "zotero-key-1234",
                accessToken = "access-token",
                refreshToken = "refresh-token",
                email = "user@example.test",
                displayName = "Test User"
            )
            secureHardware = true
            strongBoxBacked = true
        }
        val blockingStore = BlockingGeneralPrefsStore()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        blockingStore.blockKey = AppPreferences.KEY_PDF_KEEP_SCREEN_ON
        blockingStore.blockEntered = entered
        blockingStore.blockRelease = release
        val prefs = AppPreferences.createForTesting(
            secretStore = store,
            generalStore = blockingStore,
            strings = strings
        )
        val before = prefs.settingsFlow.value
        assertTrue(before.isSecureStorageAvailable)
        assertTrue(before.hasZoteroApiKey)
        assertTrue(before.hasOneDriveToken)
        store.resetCounts()
        store.corruptKey = AppPreferences.SECRET_ONEDRIVE_PKCE_VERIFIER

        val downgradeThread = Thread { prefs.oneDrivePkceCodeVerifier }
        blockingStore.blockTargetThread = downgradeThread
        downgradeThread.start()
        try {
            assertTrue(
                "downgrade snapshot build must block in readSnapshot",
                entered.await(5, TimeUnit.SECONDS)
            )
            // The downgrade already incremented to revision 1 and stored its summary. The late
            // mutation bump moves the revision to 2 without an epoch change and without a
            // publisher, which made the single publication attempt fail before the fix.
            bumpSecretRevision(prefs)
        } finally {
            release.countDown()
        }
        downgradeThread.join(5_000)
        assertFalse("downgrade thread must finish", downgradeThread.isAlive)

        val degraded = prefs.settingsFlow.value
        assertFalse("the downgraded snapshot must be published", degraded.isSecureStorageAvailable)
        assertFalse("stale pre-downgrade API key must not stay visible", degraded.hasZoteroApiKey)
        assertEquals("", degraded.maskedZoteroApiKey)
        assertFalse(degraded.hasOneDriveToken)
        assertNull(degraded.oneDriveAccountEmail)
        assertNull(degraded.oneDriveAccountDisplayName)
        assertFalse(degraded.isHardwareBackedKeystore)
        assertFalse(degraded.isStrongBoxBackedKeystore)
        assertTrue(
            "runtime fallback error must be visible: ${degraded.secureStorageError}",
            degraded.secureStorageError.orEmpty().contains(
                strings.format(
                    R.string.settings_secret_runtime_fallback,
                    AEADBadTagException::class.java.simpleName
                )
            )
        )

        val cached = cachedSummary(prefs)
        assertNotNull("the downgrade summary must be cached", cached)
        assertEquals(2L, cached!!.credentialRevision)
        assertFalse(cached.hasZoteroApiKey)

        store.resetCounts()
        prefs.themeMode = ThemeMode.DARK
        assertEquals(ThemeMode.DARK, prefs.settingsFlow.value.themeMode)
        assertFalse(prefs.settingsFlow.value.isSecureStorageAvailable)
        assertNoSecretReads(store)
    }

    // ---------------------------------------------------------------------------------------
    // Incomplete transient summaries are not cached and recover on the next publish
    // ---------------------------------------------------------------------------------------

    @Test
    fun transientFailureDuringSecretMutationDoesNotCacheIncompleteSummaryAndRecovers() {
        val store = CountingSecretStore(strings).apply {
            seed(
                apiKey = "zotero-key-1234",
                accessToken = "access-token",
                refreshToken = "refresh-token",
                email = "user@example.test",
                displayName = "Test User"
            )
        }
        val prefs = AppPreferences.createForTesting(secretStore = store, strings = strings)
        val initial = prefs.settingsFlow.value
        assertTrue(initial.hasZoteroApiKey)
        assertEquals("••••••1234", initial.maskedZoteroApiKey)
        assertTrue(initial.hasOneDriveToken)
        assertEquals("user@example.test", initial.oneDriveAccountEmail)
        assertEquals("Test User", initial.oneDriveAccountDisplayName)
        assertNull(initial.secureStorageError)

        store.failIo = true
        prefs.zoteroApiKey = "new-key-9999"
        val duringFailure = prefs.settingsFlow.value
        assertTrue(duringFailure.hasZoteroApiKey)
        assertEquals("••••••9999", duringFailure.maskedZoteroApiKey)
        assertFalse("a transient batch fills missing secrets with defaults", duringFailure.hasOneDriveToken)
        assertNull(duringFailure.oneDriveAccountEmail)
        assertNull(duringFailure.oneDriveAccountDisplayName)
        assertTrue(
            "transient error must be visible: ${duringFailure.secureStorageError}",
            duringFailure.secureStorageError.orEmpty().contains(
                strings.format(
                    R.string.settings_secret_temporarily_unavailable,
                    IOException::class.java.simpleName
                )
            )
        )
        val cachedDuringFailure = cachedSummary(prefs)
        assertNotNull(cachedDuringFailure)
        assertEquals("incomplete summary must not replace the cached summary", 0L, cachedDuringFailure!!.credentialRevision)
        assertTrue(cachedDuringFailure.hasOneDriveToken)
        assertEquals("••••••1234", cachedDuringFailure.maskedZoteroApiKey)

        store.resetCounts()
        prefs.showAutoTags = true
        assertTrue("a still-failing publish must take the slow path", store.readBatchCalls >= 1)
        assertTrue(prefs.settingsFlow.value.showAutoTags)
        assertFalse(prefs.settingsFlow.value.hasOneDriveToken)
        assertEquals(0L, cachedSummary(prefs)!!.credentialRevision)

        store.failIo = false
        store.resetCounts()
        prefs.showAutoTags = true
        assertTrue(store.readBatchCalls >= 1)
        val recovered = prefs.settingsFlow.value
        assertTrue(recovered.showAutoTags)
        assertTrue(recovered.hasZoteroApiKey)
        assertEquals("••••••9999", recovered.maskedZoteroApiKey)
        assertTrue(recovered.hasOneDriveToken)
        assertEquals("user@example.test", recovered.oneDriveAccountEmail)
        assertEquals("Test User", recovered.oneDriveAccountDisplayName)
        assertNull(recovered.secureStorageError)
        val cachedAfterRecovery = cachedSummary(prefs)
        assertNotNull(cachedAfterRecovery)
        assertEquals(1L, cachedAfterRecovery!!.credentialRevision)
        assertTrue(cachedAfterRecovery.hasOneDriveToken)
        assertEquals("••••••9999", cachedAfterRecovery.maskedZoteroApiKey)

        store.resetCounts()
        prefs.themeMode = ThemeMode.DARK
        assertEquals(ThemeMode.DARK, prefs.settingsFlow.value.themeMode)
        assertTrue(prefs.settingsFlow.value.hasOneDriveToken)
        assertNoSecretReads(store)
    }

    // ---------------------------------------------------------------------------------------
    // (e) Structure guard and sentinel leak guard
    // ---------------------------------------------------------------------------------------

    @Test
    fun summaryStructureAllowsOnlyTheEightNonSecretFields() {
        val fields = SecretSnapshotSummary::class.java.declaredFields
            .filterNot { it.isSynthetic || it.name == "\$stable" }
            .associate { it.name to it.type }
        val expected = mapOf(
            "credentialRevision" to java.lang.Long.TYPE,
            "hasZoteroApiKey" to java.lang.Boolean.TYPE,
            "maskedZoteroApiKey" to String::class.java,
            "hasOneDriveToken" to java.lang.Boolean.TYPE,
            "oneDriveAccountEmail" to String::class.java,
            "oneDriveAccountDisplayName" to String::class.java,
            "isHardwareBackedKeystore" to java.lang.Boolean.TYPE,
            "isStrongBoxBackedKeystore" to java.lang.Boolean.TYPE,
            "oneDriveScopeStatus" to OneDriveScopeStatus::class.java,
            "oneDriveSessionQuarantined" to java.lang.Boolean.TYPE,
            "zoteroIdentityMasked" to java.lang.Boolean.TYPE
        )
        assertEquals(expected, fields)
    }

    @Test
    fun cachedSummaryAndSnapshotNeverCarryRawCredentialSentinels() {
        val apiKeySentinel = "ZOTERO-API-KEY-SENTINEL-1234"
        val accessTokenSentinel = "ACCESS-TOKEN-SENTINEL-XYZ"
        val refreshTokenSentinel = "REFRESH-TOKEN-SENTINEL-XYZ"
        val pkceSentinel = "PKCE-VERIFIER-SENTINEL-XYZ"
        val oauthStateSentinel = "OAUTH-STATE-SENTINEL-XYZ"
        val emailSentinel = "sentinel@example.test"
        val displayNameSentinel = "Sentinel Display Name"

        val store = CountingSecretStore(strings).apply {
            seed(
                apiKey = apiKeySentinel,
                accessToken = accessTokenSentinel,
                refreshToken = refreshTokenSentinel,
                email = emailSentinel,
                displayName = displayNameSentinel
            )
            putSecureString(AppPreferences.SECRET_ONEDRIVE_PKCE_VERIFIER, pkceSentinel)
            putSecureString(AppPreferences.SECRET_ONEDRIVE_OAUTH_STATE, oauthStateSentinel)
        }
        val prefs = AppPreferences.createForTesting(secretStore = store, strings = strings)
        val summary = cachedSummary(prefs)
        assertNotNull(summary)
        summary!!

        val secretSentinels = listOf(
            apiKeySentinel,
            accessTokenSentinel,
            refreshTokenSentinel,
            pkceSentinel,
            oauthStateSentinel
        )
        val apiKeyPrefix = apiKeySentinel.dropLast(4)
        fun assertNoSecretLeak(owner: String, value: Any) {
            value::class.java.declaredFields
                .filter { it.type == String::class.java }
                .forEach { field ->
                    field.isAccessible = true
                    val text = field.get(value) as? String ?: return@forEach
                    secretSentinels.forEach { secret ->
                        assertFalse(
                            "$owner.${field.name} must not contain raw credential material",
                            text.contains(secret)
                        )
                    }
                    assertFalse(
                        "$owner.${field.name} must not contain an unmasked API key prefix",
                        text.contains(apiKeyPrefix)
                    )
                }
        }

        assertNoSecretLeak("SecretSnapshotSummary", summary)
        assertEquals("••••••" + apiKeySentinel.takeLast(4), summary.maskedZoteroApiKey)
        assertEquals(emailSentinel, summary.oneDriveAccountEmail)
        assertEquals(displayNameSentinel, summary.oneDriveAccountDisplayName)

        val snapshot = prefs.settingsFlow.value
        assertNoSecretLeak("AppSettingsSnapshot", snapshot)
        assertEquals("••••••" + apiKeySentinel.takeLast(4), snapshot.maskedZoteroApiKey)
        assertEquals(emailSentinel, snapshot.oneDriveAccountEmail)
        assertEquals(displayNameSentinel, snapshot.oneDriveAccountDisplayName)
    }

    // ---------------------------------------------------------------------------------------
    // (f) OAuth bookkeeping refreshes the cached summary for later non-sensitive writes
    // ---------------------------------------------------------------------------------------

    @Test
    fun oauthBookkeepingRefreshesSummarySoTheNextNonSensitiveWriteDoesNotReadSecrets() {
        val store = CountingSecretStore(strings).apply {
            seed(
                apiKey = "zotero-key-1234",
                accessToken = "access-token",
                refreshToken = "refresh-token",
                email = "user@example.test",
                displayName = "Test User"
            )
        }
        val prefs = AppPreferences.createForTesting(secretStore = store, strings = strings)
        var now = 1_000_000L
        val authManager = OneDriveAuthManager(
            prefs = prefs,
            strings = strings,
            startupSeed = prefs.oneDriveStartupSeedIfCurrent()
        ).apply { clock = { now } }
        store.resetCounts()

        // Building the authorize URL stores pending PKCE/CSRF material through non-publishing
        // setters; the manager refreshes the summary so the next preference write stays fast.
        assertTrue(authManager.buildAuthorizeUrl("client-fast-path").isSuccess)
        assertEquals(prefs.secretRevision, cachedSummary(prefs)?.credentialRevision)
        store.resetCounts()
        prefs.showAutoTags = true
        assertTrue(prefs.settingsFlow.value.showAutoTags)
        assertTrue(prefs.settingsFlow.value.hasZoteroApiKey)
        assertNoSecretReads(store)

        // Cancel clears the pending state through the same bookkeeping path.
        authManager.cancelPendingOAuthSession()
        assertEquals(prefs.secretRevision, cachedSummary(prefs)?.credentialRevision)
        store.resetCounts()
        prefs.themeMode = ThemeMode.DARK
        assertEquals(ThemeMode.DARK, prefs.settingsFlow.value.themeMode)
        assertNoSecretReads(store)

        // An expired callback clears stale PKCE state from the pre-validation path too.
        assertTrue(authManager.buildAuthorizeUrl("client-expired").isSuccess)
        now += 11L * 60L * 1_000L
        assertFalse(
            authManager.isValidPendingOAuthCallbackUrl("zoterood://oauth/callback?code=c&state=any")
        )
        assertEquals(prefs.secretRevision, cachedSummary(prefs)?.credentialRevision)
        store.resetCounts()
        prefs.cacheLimitBytes = 300L * 1024L * 1024L
        assertEquals(300L * 1024L * 1024L, prefs.settingsFlow.value.cacheLimitBytes)
        assertNoSecretReads(store)
    }
}
