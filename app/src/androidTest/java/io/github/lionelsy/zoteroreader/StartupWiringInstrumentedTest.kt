package io.github.lionelsy.zoteroreader

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Drives the real [ZoteroOdApplication] startup path to check the two seams the application owns:
 *
 * - its deterministic critical-dependency warm-up sweeps leftover `.part` files under the real
 *   cache root, reclaiming bytes a killed process left behind;
 * - the installed crash recorder resolves the stored credentials on demand through the
 *   application's late-bound provider, so a crash or diagnostic text never shows a bare stored
 *   credential, yet nothing forces preferences before they are ready.
 */
@RunWith(AndroidJUnit4::class)
class StartupWiringInstrumentedTest {

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    @Test
    fun appStartupWarmUpSweepsOrphanPartFiles() {
        val cacheRoot = File(app.filesDir, "pdf_cache").apply { mkdirs() }
        val keyDir = File(cacheRoot, "STARTUP_ORPHAN_${System.nanoTime()}").apply { mkdirs() }
        val part = File(keyDir, "Paper.pdf.1a2b3c4d.part").apply {
            writeBytes("%PDF-1.7 interrupted download".toByteArray())
            val oldTimestamp = System.currentTimeMillis() - 2 * 60 * 60 * 1000L
            assertTrue(
                "the fixture must carry an old timestamp",
                setLastModified(oldTimestamp)
            )
        }
        try {
            // Re-run the process-start callback on the real application instance so the sweep is
            // reached through the production startup path, not through a test-only helper.
            val onCreate = ZoteroOdApplication::class.java.getDeclaredMethod("onCreate")
            onCreate.isAccessible = true
            onCreate.invoke(app)

            val deadline = System.currentTimeMillis() + 20_000L
            while (part.exists() && System.currentTimeMillis() < deadline) {
                Thread.sleep(50L)
            }
            assertFalse(
                "the application startup must reclaim a stale staging file under files/pdf_cache",
                part.exists()
            )
        } finally {
            part.delete()
            keyDir.deleteRecursively()
        }
    }

    @Test
    fun appStartupCrashRecorderRedactsEveryStoredCredential() {
        val prefs = app.prefs
        val originals = listOf(
            prefs.zoteroApiKey,
            prefs.oneDriveAccessToken,
            prefs.oneDriveRefreshToken,
            prefs.oneDrivePkceCodeVerifier,
            prefs.oneDriveOAuthState
        )
        val secrets = listOf(
            "STARTUP_ZOTERO_KEY_11111",
            "STARTUP_ONEDRIVE_ACCESS_22222",
            "STARTUP_ONEDRIVE_REFRESH_33333",
            "STARTUP_PKCE_VERIFIER_44444",
            "STARTUP_OAUTH_STATE_55555"
        )
        try {
            prefs.zoteroApiKey = secrets[0]
            prefs.oneDriveAccessToken = secrets[1]
            prefs.oneDriveRefreshToken = secrets[2]
            prefs.oneDrivePkceCodeVerifier = secrets[3]
            prefs.oneDriveOAuthState = secrets[4]

            val sanitized = SafeCrashRecorder.sanitizeForDisplay(
                "diagnostic failure mentioning " + secrets.joinToString(" and "),
                SafeCrashRecorder.extraSecretsForDisplay()
            )
            for (secret in secrets) {
                assertFalse(
                    "the startup-installed crash sanitizer must not expose stored credential $secret: $sanitized",
                    sanitized.contains(secret)
                )
            }
            assertTrue(
                "stored credentials must be replaced by the redaction marker",
                sanitized.contains("[REDACTED]")
            )
        } finally {
            prefs.zoteroApiKey = originals[0]
            prefs.oneDriveAccessToken = originals[1]
            prefs.oneDriveRefreshToken = originals[2]
            prefs.oneDrivePkceCodeVerifier = originals[3]
            prefs.oneDriveOAuthState = originals[4]
        }
    }
}
