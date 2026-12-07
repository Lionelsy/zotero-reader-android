package io.github.lionelsy.zoteroreader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Locks the removal of members that had no production caller: an unused `ZoteroKeyInfo` overload,
 * an adopt counter with no caller, and an interface member reached only from inside
 * `adoptRestoredSession`. A source-level check is used because compilation alone would let a new
 * unused overload or a re-widened interface member back in without failing anything.
 */
class ReviewLeftoverContractTest {

    private fun mainSource(relativePath: String): String {
        val file = File("src/main/java/io/github/lionelsy/zoteroreader/$relativePath")
        assertTrue("missing source file: ${file.absolutePath}", file.exists())
        return file.readText().replace("\r\n", "\n")
    }

    @Test
    fun accountSwitchPolicyKeepsOnlyTheFourFieldBetweenOverload() {
        val policy = mainSource("data/zotero/ZoteroAccountSwitch.kt")
        assertEquals(
            "only the four-field overload has a production caller (ConfigBackup.planImport)",
            1,
            Regex("""fun between\(""").findAll(policy).count()
        )
        assertFalse(
            "the ZoteroKeyInfo overload existed only for tests",
            policy.contains("incoming: ZoteroKeyInfo")
        )
    }

    @Test
    fun oneDriveAuthServiceNoLongerExposesTheCacheOnlyRefresh() {
        val service = mainSource("domain/Contracts.kt")
        assertFalse(
            "refreshAccountStateFromPrefs must not be an interface member: production calls it only inside adoptRestoredSession",
            service.contains("refreshAccountStateFromPrefs")
        )
        val manager = mainSource("data/onedrive/OneDriveAuthManager.kt")
        assertTrue(
            "the manager keeps the cache-only refresh as an internal helper",
            manager.contains("internal fun refreshAccountStateFromPrefs()")
        )
        assertTrue(
            "adoptRestoredSession is the production caller",
            manager.contains("refreshAccountStateFromPrefs()")
        )
    }

    @Test
    fun fakeOneDriveAuthServiceNoLongerKeepsTheUnreadAdoptCounter() {
        val fake = File("src/test/java/io/github/lionelsy/zoteroreader/data/onedrive/OneDriveTestFakes.kt")
        assertTrue("missing fake: ${fake.absolutePath}", fake.isFile)
        assertFalse(
            "adoptRestoredSessionCount was incremented but never read",
            fake.readText().contains("adoptRestoredSessionCount")
        )
    }
}
