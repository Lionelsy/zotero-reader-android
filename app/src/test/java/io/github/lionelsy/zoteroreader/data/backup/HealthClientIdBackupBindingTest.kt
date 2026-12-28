package io.github.lionelsy.zoteroreader.data.backup

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.InMemoryGeneralPrefsStore
import io.github.lionelsy.zoteroreader.data.prefs.TestGeneralPrefsStore
import io.github.lionelsy.zoteroreader.data.prefs.persistentPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * H2-01 red-newapi backup binding tests (#19–#20): a restored active OneDrive session records its
 * Client ID as the durable issued record, and a failure after the OneDrive block rolls the issued
 * record back to its previous value.
 */
class HealthClientIdBackupBindingTest {

    private val strings = ResourceFileAppStrings()

    @Test
    fun apply_restoredBackupRecordsItsClientIdAsIssuedRecord() {
        val general = TestGeneralPrefsStore()
        val prefs = persistentPrefs(strings, general = general)
        val payload = ConfigBackupPayload(
            oneDrive = OneDriveConfigBackup(
                clientId = "backup-client",
                refreshToken = "backup-refresh",
                accountEmail = "backup@example.com",
                accountDisplayName = "Backup User"
            )
        )

        val report = ConfigBackupManager.apply(prefs, payload, strings)

        assertTrue(report.restoredOneDrive)
        assertEquals("backup-client", prefs.oneDriveClientId)
        assertEquals("backup-refresh", prefs.oneDriveRefreshToken)
        assertEquals("backup@example.com", prefs.oneDriveAccountEmail)
        assertEquals("Backup User", prefs.oneDriveAccountDisplayName)
        assertEquals("backup-client", prefs.oneDriveIssuedClientId)
        assertNull(prefs.oneDriveAccessToken)
        assertNotNull(prefs.oneDriveSessionCommitId)
    }

    @Test
    fun apply_failureAfterOneDriveBlock_restoresPreviousIssuedRecord() {
        val base = InMemoryGeneralPrefsStore().apply {
            putLong(AppPreferences.KEY_CACHE_LIMIT_BYTES, 104_857_600L)
        }
        val general = TestGeneralPrefsStore(base = base, failOnPutLongValues = setOf(104_857_600L))
        val prefs = persistentPrefs(strings, general = general)
        prefs.oneDriveClientId = "old-client"
        prefs.oneDriveIssuedClientId = "old-client"
        prefs.oneDriveBasePath = "Old/Path"
        prefs.oneDriveAccessToken = "old-access"
        prefs.oneDriveRefreshToken = "old-refresh"
        prefs.oneDriveAccountEmail = "old@example.com"
        prefs.oneDriveAccountDisplayName = "Old User"
        prefs.oneDriveTokenExpiresAt = FUTURE_EXPIRES_AT
        val payload = ConfigBackupPayload(
            oneDrive = OneDriveConfigBackup(
                clientId = "backup-client",
                basePath = "Backup/Path",
                refreshToken = "backup-refresh",
                accountEmail = "backup@example.com",
                accountDisplayName = "Backup User"
            ),
            preferences = PreferencesConfigBackup(cacheLimitBytes = 104_857_600L)
        )

        val thrown = runCatching { ConfigBackupManager.apply(prefs, payload, strings) }
            .exceptionOrNull()

        assertTrue(thrown is IllegalStateException)
        assertFalse(thrown is ConfigBackupStorageLostException)
        val error = thrown as IllegalStateException
        assertEquals("refusing to persist 104857600", error.message)
        assertTrue(
            error.suppressed.any {
                it is IllegalStateException && it.message == "refusing to persist 104857600"
            }
        )
        assertEquals("old-client", prefs.oneDriveClientId)
        assertEquals("old-client", prefs.oneDriveIssuedClientId)
        assertEquals("old-client", general.getString(AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID))
        assertNull(prefs.oneDriveSessionCommitId)
        assertEquals("old-refresh", prefs.oneDriveRefreshToken)
        assertEquals("old@example.com", prefs.oneDriveAccountEmail)
        assertEquals("Old User", prefs.oneDriveAccountDisplayName)
        assertEquals("old-access", prefs.oneDriveAccessToken)
        assertEquals("Old/Path", prefs.oneDriveBasePath)
        assertNotEquals("backup-client", prefs.oneDriveClientId)
        assertNotEquals("backup-client", prefs.oneDriveIssuedClientId)
        assertNotEquals("backup-client", prefs.oneDriveSessionCommitId)
        assertTrue(prefs.allCredentialWritesPersisted)
        assertFalse(prefs.hasParkedSecretWrites)
        assertFalse(prefs.oneDriveSessionQuarantined)
    }

    private companion object {
        /** A fixed timestamp safely in the future (2100-01-01T00:00:00Z). */
        const val FUTURE_EXPIRES_AT = 4_102_444_800_000L
    }
}
