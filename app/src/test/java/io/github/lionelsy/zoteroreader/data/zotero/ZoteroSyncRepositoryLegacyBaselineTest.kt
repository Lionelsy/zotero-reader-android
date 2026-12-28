package io.github.lionelsy.zoteroreader.data.zotero

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.ZoteroKeyInfo
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

/**
 * H2-03 red-existing T1 (baseline probe): a failing account-switch cleanup must not be swallowed
 * while the new Zotero identity is written and the save is reported as successful.
 *
 * Every symbol used here exists at the baseline commit, so this file compiles against the
 * baseline and fails at run time (1 runtime-red method, 0 GREEN_GUARD).
 */
class ZoteroSyncRepositoryLegacyBaselineTest {

    private val strings = ResourceFileAppStrings()

    private lateinit var dao: ZoteroSyncRepositoryTest.FakeLibraryDao
    private lateinit var prefs: AppPreferences

    @Before
    fun setUp() {
        dao = ZoteroSyncRepositoryTest.FakeLibraryDao()
        prefs = AppPreferences.createForTesting(strings = strings)
    }

    @Test
    fun healthSwitchCleanup() = runBlocking {
        prefs.zoteroApiKey = "test"
        prefs.zoteroUserId = "123456"
        prefs.zoteroUsername = "Old"
        prefs.zoteroReadOnlyVerified = false
        var cleanup = false
        val repo = ZoteroSyncRepository(
            libraryDao = dao,
            prefs = prefs,
            okHttpClient = OkHttpClient(),
            onAccountSwitched = {
                cleanup = true
                throw IOException("test cache unavailable")
            },
            strings = strings
        )
        val info = ZoteroKeyInfo(
            key = "test2",
            userId = "222222",
            username = "B",
            canReadLibrary = true,
            readOnlyVerified = true
        )
        val result = repo.saveVerifiedApiKey(info, "123456")

        assertTrue(cleanup)
        assertFalse("save success=${result.isSuccess}, user=${prefs.zoteroUserId}", result.isSuccess)
        assertEquals("123456", prefs.zoteroUserId)
        assertEquals("test", prefs.zoteroApiKey)
        assertEquals("Old", prefs.zoteroUsername)
        assertFalse(prefs.zoteroReadOnlyVerified)
    }
}
