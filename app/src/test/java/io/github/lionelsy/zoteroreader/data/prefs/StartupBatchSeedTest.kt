package io.github.lionelsy.zoteroreader.data.prefs

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.onedrive.OneDriveAuthManager
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * JVM behaviour tests for the startup secret batch snapshot, derived OneDrive seed revision and
 * the resilient pending overlay. No source text is inspected.
 */
class StartupBatchSeedTest {

    private val strings = ResourceFileAppStrings()

    private class CountingSecretStore(
        override val strings: io.github.lionelsy.zoteroreader.domain.AppStrings
    ) : SecretStore, BatchSecretReader {
        override val isHardwareBackedPersistent: Boolean = true
        override val isInsideSecureHardware: Boolean = true
        override val isStrongBoxBacked: Boolean = false

        val stringsMap = LinkedHashMap<String, String>()
        val longsMap = LinkedHashMap<String, Long>()
        var batchCalls = 0
        var getStringCalls = 0
        var getLongCalls = 0
        var putCalls = 0

        fun resetCounts() {
            batchCalls = 0
            getStringCalls = 0
            getLongCalls = 0
            putCalls = 0
        }

        override fun getString(key: String): String? {
            getStringCalls++
            return stringsMap[key]
        }

        override fun putString(key: String, value: String?) {
            putCalls++
            if (value == null) stringsMap.remove(key) else stringsMap[key] = value
        }

        override fun getLong(key: String, defaultValue: Long): Long {
            getLongCalls++
            return longsMap[key] ?: defaultValue
        }

        override fun putLong(key: String, value: Long) {
            putCalls++
            longsMap[key] = value
        }

        override fun removeKeys(vararg keys: String) {
            putCalls++
            keys.forEach {
                stringsMap.remove(it)
                longsMap.remove(it)
            }
        }

        override fun clearAll() {
            putCalls++
            stringsMap.clear()
            longsMap.clear()
        }

        override fun readBatch(request: SecretBatchRequest): SecretBatchResult {
            batchCalls++
            val values = LinkedHashMap<String, SecretBatchValue>()
            request.stringKeys.forEach { key ->
                values[key] = SecretBatchValue.Text(stringsMap[key])
            }
            request.longKeys.forEach { key ->
                values[key] = SecretBatchValue.Number(
                    longsMap[key] ?: request.longDefaults[key] ?: 0L
                )
            }
            return SecretBatchResult(values)
        }
    }

    private fun seededStore(): CountingSecretStore = CountingSecretStore(strings).apply {
        stringsMap[AppPreferences.SECRET_ZOTERO_API_KEY] = "zotero-key-1234"
        stringsMap[AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN] = "access-token"
        stringsMap[AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN] = "refresh-token"
        stringsMap[AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL] = "user@example.test"
        stringsMap[AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME] = "Test User"
        longsMap[AppPreferences.SECRET_ONEDRIVE_TOKEN_EXPIRES_AT] = 123_456L
    }

    @Test
    fun initialSnapshotAndDiagnosticsReadTheSecretStoreInOneBatch() {
        val store = seededStore()
        val prefs = AppPreferences.createForTesting(secretStore = store, strings = strings)

        assertEquals("startup snapshot must decrypt once", 1, store.batchCalls)
        assertEquals(0, store.getStringCalls)
        assertEquals(0, store.getLongCalls)
        val snapshot = prefs.settingsFlow.value
        assertTrue(snapshot.hasZoteroApiKey)
        assertTrue(snapshot.hasOneDriveToken)
        assertEquals("••••••1234", snapshot.maskedZoteroApiKey)
        assertEquals("user@example.test", snapshot.oneDriveAccountEmail)
        assertEquals("Test User", snapshot.oneDriveAccountDisplayName)
        assertTrue(snapshot.isHardwareBackedKeystore)
        assertFalse(snapshot.isStrongBoxBackedKeystore)

        store.resetCounts()
        val diagnostics = prefs.diagnosticsSecretValues()
        assertEquals(1, store.batchCalls)
        assertEquals(0, store.getStringCalls)
        assertTrue(diagnostics.contains("zotero-key-1234"))
        assertTrue(diagnostics.contains("access-token"))
        assertTrue(diagnostics.contains("Test User"))
    }

    @Test
    fun startupSeedReusesSnapshotAndRebuildsAfterEverySecretRevisionChange() {
        val store = seededStore()
        val prefs = AppPreferences.createForTesting(secretStore = store, strings = strings)
        store.resetCounts()

        val first = prefs.oneDriveStartupSeedIfCurrent()
        assertEquals("the startup snapshot is reused while no secret changed", 0, store.batchCalls)
        assertEquals(prefs.secretRevision, first.credentialRevision)
        assertTrue(first.hasAccessToken)
        assertTrue(first.hasRefreshToken)
        assertTrue(first.hasAnySessionMaterial)
        assertTrue(first.account.isSignedIn)
        assertEquals("Test User", first.account.displayName)
        assertEquals("user@example.test", first.account.email)
        assertEquals(123_456L, first.account.expiresAtMillis)

        store.resetCounts()
        prefs.oneDrivePkceCodeVerifier = "pkce-verifier"
        val afterPkce = prefs.oneDriveStartupSeedIfCurrent()
        assertEquals("a write through a non-snapshot setter still bumps the revision", 1, store.batchCalls)
        assertTrue(afterPkce.credentialRevision > first.credentialRevision)

        store.resetCounts()
        prefs.oneDriveAccessToken = "new-access"
        val afterToken = prefs.oneDriveStartupSeedIfCurrent()
        assertEquals("token setter emits a snapshot and the new revision rebuilds once", 2, store.batchCalls)
        assertTrue(afterToken.credentialRevision > afterPkce.credentialRevision)
        assertEquals("new-access", store.stringsMap[AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN])

        store.resetCounts()
        prefs.clearOneDriveSession()
        val afterClear = prefs.oneDriveStartupSeedIfCurrent()
        assertTrue(afterClear.credentialRevision > afterToken.credentialRevision)
        assertFalse(afterClear.hasAccessToken)
        assertFalse(afterClear.hasRefreshToken)
        assertFalse(afterClear.hasAnySessionMaterial)
        assertFalse(afterClear.account.isSignedIn)
    }

    @Test
    fun authManagerConsumesSeedWithoutSecretReadsAndFallsBackWhenRevisionIsStale() {
        val store = seededStore()
        val prefs = AppPreferences.createForTesting(secretStore = store, strings = strings)
        val seed = prefs.oneDriveStartupSeedIfCurrent()
        store.resetCounts()

        val manager = OneDriveAuthManager(
            prefs = prefs,
            okHttpClient = OkHttpClient(),
            strings = strings,
            startupSeed = seed
        )
        assertEquals("seed-backed construction must not touch secret getters", 0, store.getStringCalls)
        assertEquals(0, store.getLongCalls)
        assertEquals(0, store.batchCalls)
        val account = manager.accountState.value
        assertTrue(account.isSignedIn)
        assertEquals("Test User", account.displayName)
        assertEquals("user@example.test", account.email)
        assertEquals(123_456L, account.expiresAtMillis)

        prefs.oneDriveAccountDisplayName = "Renamed User"
        store.resetCounts()
        val stale = OneDriveAuthManager(
            prefs = prefs,
            okHttpClient = OkHttpClient(),
            strings = strings,
            startupSeed = seed
        )
        assertNotNull(stale.accountState.value)
        assertEquals(
            "a stale seed must be rebuilt from storage rather than trusted",
            "Renamed User",
            stale.accountState.value.displayName
        )
        assertTrue("stale fallback performs real reads", store.getStringCalls > 0 || store.getLongCalls > 0)
    }

    @Test
    fun clearTransientSignOutAndZoteroCredentialClearAllBumpTheStartupSeedRevision() {
        val store = seededStore()
        val prefs = AppPreferences.createForTesting(secretStore = store, strings = strings)
        val initial = prefs.oneDriveStartupSeedIfCurrent()
        prefs.clearTransientPkceState()
        val afterTransient = prefs.oneDriveStartupSeedIfCurrent()
        assertTrue(afterTransient.credentialRevision > initial.credentialRevision)
        prefs.signOutOneDriveSession()
        val afterSignOut = prefs.oneDriveStartupSeedIfCurrent()
        assertTrue(afterSignOut.credentialRevision > afterTransient.credentialRevision)
        assertFalse(afterSignOut.account.isSignedIn)
        prefs.zoteroApiKey = "another-key"
        val beforeRemoval = prefs.oneDriveStartupSeedIfCurrent()
        prefs.clearZoteroCredentials()
        val afterRemoval = prefs.oneDriveStartupSeedIfCurrent()
        assertTrue(afterRemoval.credentialRevision > beforeRemoval.credentialRevision)
    }

    @Test
    fun resilientBatchKeepsPendingWritesAndFallsBackForNonBatchDelegates() {
        val delegate = object : SecretStore {
            override val strings = this@StartupBatchSeedTest.strings
            override val isHardwareBackedPersistent: Boolean = true
            var writesFail = true
            var reads = 0
            val base = mutableMapOf("stored" to "old")
            override fun getString(key: String): String? {
                reads++
                return base[key]
            }
            override fun putString(key: String, value: String?) {
                if (writesFail) throw IOException("disk unavailable")
                if (value == null) base.remove(key) else base[key] = value
            }
            override fun getLong(key: String, defaultValue: Long): Long {
                reads++
                return defaultValue
            }
            override fun putLong(key: String, value: Long) {
                if (writesFail) throw IOException("disk unavailable")
            }
            override fun removeKeys(vararg keys: String) {
                if (writesFail) throw IOException("disk unavailable")
                keys.forEach(base::remove)
            }
            override fun clearAll() {
                if (writesFail) throw IOException("disk unavailable")
                base.clear()
            }
        }
        val resilient = ResilientSecretStore(delegate)
        resilient.putString("pending", "fresh")

        val batch = resilient.readBatch(
            SecretBatchRequest(
                stringKeys = setOf("pending", "stored"),
                longKeys = setOf("missing"),
                longDefaults = mapOf("missing" to 7L)
            )
        )
        assertEquals(SecretBatchValue.Text("fresh"), batch.values["pending"])
        assertEquals(SecretBatchValue.Text("old"), batch.values["stored"])
        assertEquals(SecretBatchValue.Number(7L), batch.values["missing"])
    }
}
