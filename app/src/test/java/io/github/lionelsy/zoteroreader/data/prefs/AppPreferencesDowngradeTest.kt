package io.github.lionelsy.zoteroreader.data.prefs

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.domain.AppStrings
import org.junit.Assert.assertEquals
import java.io.IOException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.AEADBadTagException

/** Regression tests for runtime Keystore downgrade callback locking and seed invalidation. */
class AppPreferencesDowngradeTest {

    private val strings = ResourceFileAppStrings()

    private class CorruptibleStore(override val strings: AppStrings) : SecretStore, BatchSecretReader {
        override val isHardwareBackedPersistent: Boolean = true
        override val isInsideSecureHardware: Boolean = true
        private val normal = InMemorySecretStore(strings).apply {
            putString(AppPreferences.SECRET_ZOTERO_API_KEY, "zotero-key")
            putString(AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN, "access-token")
            putString(AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN, "refresh-token")
            putString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL, "user@example.test")
            putString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME, "Test User")
            putLong(AppPreferences.SECRET_ONEDRIVE_TOKEN_EXPIRES_AT, 1234L)
        }
        val readerEntered = CountDownLatch(1)
        val allowCorruption = CountDownLatch(1)
        @Volatile var corruptKey: String? = null

        override fun getString(key: String): String? {
            if (key == corruptKey) {
                readerEntered.countDown()
                allowCorruption.await(5, TimeUnit.SECONDS)
                throw AEADBadTagException("corrupt container")
            }
            return normal.getString(key)
        }

        override fun putString(key: String, value: String?) = normal.putString(key, value)
        override fun getLong(key: String, defaultValue: Long): Long = normal.getLong(key, defaultValue)
        override fun putLong(key: String, value: Long) = normal.putLong(key, value)
        override fun removeKeys(vararg keys: String) = normal.removeKeys(*keys)
        override fun clearAll() = normal.clearAll()
        override fun readBatch(request: SecretBatchRequest): SecretBatchResult = normal.readBatch(request)
    }

    @Test
    fun getterDowngradeDoesNotDeadlockWithAConcurrentSecretMutationAndInvalidatesTheSeed() {
        val store = CorruptibleStore(strings)
        val prefs = AppPreferences.createForTesting(secretStore = store, strings = strings)
        val seedBefore = prefs.oneDriveStartupSeedIfCurrent()
        assertTrue(seedBefore.account.isSignedIn)
        store.corruptKey = AppPreferences.SECRET_ZOTERO_API_KEY

        val failures = mutableListOf<Throwable>()
        val reader = Thread {
            runCatching { prefs.zoteroApiKey }.onFailure { synchronized(failures) { failures += it } }
        }
        reader.start()
        assertTrue("getter must enter the resilient store lock", store.readerEntered.await(5, TimeUnit.SECONDS))

        val mutation = Thread {
            runCatching {
                prefs.readSecretBatch(SecretBatchRequest(stringKeys = setOf("other")))
            }.onFailure { synchronized(failures) { failures += it } }
        }
        mutation.start()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (mutation.state != Thread.State.BLOCKED && System.nanoTime() < deadline) {
            Thread.sleep(10)
        }
        assertEquals("mutation must hold secretStateLock while blocked on the resilient lock", Thread.State.BLOCKED, mutation.state)

        store.allowCorruption.countDown()
        reader.join(5_000)
        mutation.join(5_000)
        assertFalse("getter must finish without ABBA deadlock", reader.isAlive)
        assertFalse("mutation must finish after the downgrade callback publishes", mutation.isAlive)
        assertTrue(failures.toString(), failures.isEmpty())

        val snapshot = prefs.settingsFlow.value
        assertFalse("downgraded snapshot must stop claiming the API key is saved", snapshot.hasZoteroApiKey)
        assertFalse(snapshot.hasOneDriveToken)
        val seedAfter = prefs.oneDriveStartupSeedIfCurrent()
        assertTrue("downgrade bumps the revision", seedAfter.credentialRevision > seedBefore.credentialRevision)
        assertFalse("a cached pre-downgrade signed-in seed must not be reused", seedAfter.account.isSignedIn)
    }

    @Test
    fun pendingRemoveAndTypeMismatchInResilientBatchFollowTheOverlayContract() {
        val delegate = object : SecretStore {
            override val strings = this@AppPreferencesDowngradeTest.strings
            override val isHardwareBackedPersistent: Boolean = true
            override fun getString(key: String): String? = if (key == "stored") "old" else null
            override fun putString(key: String, value: String?) {
                throw IOException("disk unavailable")
            }
            override fun getLong(key: String, defaultValue: Long): Long = defaultValue
            override fun putLong(key: String, value: Long) {
                throw IOException("disk unavailable")
            }
            override fun removeKeys(vararg keys: String) {
                throw IOException("disk unavailable")
            }
            override fun clearAll() = Unit
        }
        val resilient = ResilientSecretStore(delegate)
        // Non-fallback transient delegate: writes are parked and visible to batch reads.
        resilient.removeKeys("stored")
        resilient.putString("mixed", "text")
        resilient.putLong("number", 9L)
        val batch = resilient.readBatch(
            SecretBatchRequest(
                stringKeys = setOf("stored", "number"),
                longKeys = setOf("mixed", "missing"),
                longDefaults = mapOf("missing" to 7L)
            )
        )
        assertEquals(SecretBatchValue.Text(null), batch.values["stored"])
        assertEquals("a parked PutLong reads as no string", SecretBatchValue.Text(null), batch.values["number"])
        assertEquals("a parked PutString reads as the long default", SecretBatchValue.Number(0L), batch.values["mixed"])
        assertEquals(SecretBatchValue.Number(7L), batch.values["missing"])
    }
}
