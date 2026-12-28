package io.github.lionelsy.zoteroreader.data.backup

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

/**
 * H2-02 red-existing: exporting a configuration backup must fail instead of silently dropping the
 * OneDrive refresh token when reading it fails transiently.
 *
 * Every symbol used here exists at the baseline commit, so this file compiles against the
 * baseline and fails at run time (1 runtime-red method, 0 GREEN_GUARD).
 */
class ConfigBackupCaptureBaselineTest {

    private val strings = ResourceFileAppStrings()

    @Test
    fun captureWithTransientRefreshReadFailure_mustFailInsteadOfDroppingRefreshToken() {
        val fixture = OldStateFixture(strings)
        fixture.fake.getFailure = { key ->
            if (key == AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN) {
                IOException("read down")
            } else {
                null
            }
        }

        assertThrows(ConfigBackupException::class.java) {
            ConfigBackupManager.capture(fixture.prefs, nowMillis = 1L)
        }
    }
}
