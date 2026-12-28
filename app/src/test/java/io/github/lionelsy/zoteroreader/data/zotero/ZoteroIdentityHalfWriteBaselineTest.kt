package io.github.lionelsy.zoteroreader.data.zotero

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.GeneralPrefsStore
import io.github.lionelsy.zoteroreader.data.prefs.InMemoryGeneralPrefsStore
import io.github.lionelsy.zoteroreader.data.prefs.InMemorySecretStore
import io.github.lionelsy.zoteroreader.domain.ZoteroKeyInfo
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * H2-02 red-existing: saving a verified Zotero Key must never leave the new Key paired with a
 * half-written identity when one identity field cannot be persisted.
 *
 * Every symbol used here exists at the baseline commit, so this file compiles against the
 * baseline and fails at run time (1 runtime-red method, 0 GREEN_GUARD).
 */
class ZoteroIdentityHalfWriteBaselineTest {

    private val strings = ResourceFileAppStrings()

    /**
     * General store with every member delegated explicitly (no `by` delegation), so a durable write
     * path that calls `putString` on `this` is refused for the username value while every other
     * write reaches the backing store.
     */
    private class FailingGeneralStore(
        private val backing: GeneralPrefsStore = InMemoryGeneralPrefsStore()
    ) : GeneralPrefsStore {
        override fun getString(key: String): String? = backing.getString(key)

        override fun putString(key: String, value: String?) {
            if (key == AppPreferences.KEY_ZOTERO_USERNAME && value == "new-user") {
                throw IllegalStateException("Preference write failed")
            }
            backing.putString(key, value)
        }

        override fun getLong(key: String, defaultValue: Long): Long =
            backing.getLong(key, defaultValue)

        override fun putLong(key: String, value: Long) = backing.putLong(key, value)

        override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
            backing.getBoolean(key, defaultValue)

        override fun putBoolean(key: String, value: Boolean) = backing.putBoolean(key, value)

        override fun removeKeys(vararg keys: String) = backing.removeKeys(*keys)
    }

    @Test
    fun failedSaveWithUsernameWriteFailure_mustNotLeaveNewKeyWithMixedIdentity() {
        val prefs = AppPreferences.createForTesting(
            secretStore = InMemorySecretStore(strings),
            generalStore = FailingGeneralStore(),
            strings = strings
        )
        prefs.zoteroApiKey = "OLD_KEY"
        prefs.zoteroUserId = "111"
        prefs.zoteroUsername = "old-user"
        prefs.zoteroReadOnlyVerified = false

        val repo = ZoteroSyncRepository(
            libraryDao = ZoteroSyncRepositoryTest.FakeLibraryDao(),
            prefs = prefs,
            okHttpClient = OkHttpClient(),
            strings = strings
        )
        val info = ZoteroKeyInfo(
            userId = "222",
            username = "new-user",
            key = "NEW_KEY",
            canReadLibrary = true,
            readOnlyVerified = true
        )

        runBlocking {
            repo.saveVerifiedApiKey(info, confirmedSwitchFromUserId = "111")
        }

        val identity = Triple(prefs.zoteroApiKey, prefs.zoteroUserId, prefs.zoteroUsername)
        val oldPair = Triple<String?, String?, String?>("OLD_KEY", "111", "old-user")
        val newPair = Triple<String?, String?, String?>("NEW_KEY", "222", "new-user")
        val allCleared = Triple<String?, String?, String?>(null, null, null)
        assertTrue(
            "Identity must be the old pair, the new pair, or cleared, never a half-write: $identity",
            identity == oldPair || identity == newPair || identity == allCleared
        )
    }
}
