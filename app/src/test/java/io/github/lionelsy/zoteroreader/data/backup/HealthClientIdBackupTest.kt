package io.github.lionelsy.zoteroreader.data.backup

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.prefs.persistentPrefs
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * H2-01 red-existing behaviour test (#10): importing a signed-out OneDrive backup must not change
 * the Client ID or base path while the device still holds an access token for the configured app.
 *
 * Every symbol used here exists on the baseline, so this file compiles there and compiles into the
 * red-existing tier: the test is RED at run time until the signed-out branch requires the access
 * token and account profile to be absent as well as the refresh token.
 */
class HealthClientIdBackupTest {

    private val strings = ResourceFileAppStrings()

    @Test
    fun apply_signedOutBackupWithAccessTokenOnly_doesNotChangeClientId() {
        val prefs = persistentPrefs(strings)
        prefs.oneDriveClientId = "device-client"
        prefs.oneDriveBasePath = "Device/storage"
        prefs.oneDriveAccessToken = "device-access"
        prefs.oneDriveTokenExpiresAt = System.currentTimeMillis() + 3_600_000L
        prefs.oneDriveRefreshToken = null

        val payload = ConfigBackupPayload(
            oneDrive = OneDriveConfigBackup(
                clientId = "backup-client",
                basePath = "Backup/storage"
            )
        )

        // Applying the backup must not throw.
        ConfigBackupManager.apply(prefs, payload, strings)

        assertEquals("device-client", prefs.oneDriveClientId)
        assertEquals("Device/storage", prefs.oneDriveBasePath)
        assertEquals("device-access", prefs.oneDriveAccessToken)
    }
}
