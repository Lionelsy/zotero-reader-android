package io.github.lionelsy.zoteroreader.data.prefs

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.currentCrashSanitizerSecrets
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Explicit credential stripping for crash and diagnostics output: every stored UI-visible secret
 * (Zotero key, OneDrive access/refresh tokens, pending PKCE verifier and OAuth state) is handed
 * to the sanitizer, and the late-bound provider never forces uninitialized preferences.
 */
class AppPreferencesDiagnosticsSecretsTest {

    private val strings = ResourceFileAppStrings()

    private fun newPrefs(): AppPreferences = AppPreferences(
        secretStore = InMemorySecretStore(strings),
        generalStore = InMemoryGeneralPrefsStore()
    )

    @Test
    fun diagnosticsSecretValuesIncludesEveryStoredCredentialAndProviderRedactsBareValues() {
        val prefs = newPrefs()
        assertTrue(prefs.diagnosticsSecretValues().isEmpty())

        val values = listOf(
            "BARE_ZOTERO_KEY_11111",
            "BARE_ONEDRIVE_ACCESS_22222",
            "BARE_ONEDRIVE_REFRESH_33333",
            "BARE_PKCE_VERIFIER_44444",
            "BARE_OAUTH_STATE_55555"
        )
        prefs.zoteroApiKey = values[0]
        prefs.oneDriveAccessToken = values[1]
        prefs.oneDriveRefreshToken = values[2]
        prefs.oneDrivePkceCodeVerifier = values[3]
        prefs.oneDriveOAuthState = values[4]

        assertEquals(values.toSet(), prefs.diagnosticsSecretValues().toSet())

        try {
            SafeCrashRecorder.setExtraSecretsProvider { prefs.diagnosticsSecretValues() }
            val sanitized = SafeCrashRecorder.sanitizeForDisplay(
                "diagnostic failure mentioning " + values.joinToString(" and ")
            )
            values.forEach { secret ->
                assertFalse(
                    "display text must not contain stored credential $secret: $sanitized",
                    sanitized.contains(secret)
                )
            }
            assertTrue(sanitized.contains("[REDACTED]"))
        } finally {
            SafeCrashRecorder.setExtraSecretsProvider(null)
        }
    }

    @Test
    fun currentCrashSanitizerSecretsDoesNotForceUninitializedPrefsAndSeesEveryCredential() {
        val prefs = newPrefs()
        val values = listOf(
            "BARE_ZOTERO_KEY_66666",
            "BARE_ONEDRIVE_ACCESS_77777",
            "BARE_ONEDRIVE_REFRESH_88888",
            "BARE_PKCE_VERIFIER_99999",
            "BARE_OAUTH_STATE_00000"
        )
        prefs.zoteroApiKey = values[0]
        prefs.oneDriveAccessToken = values[1]
        prefs.oneDriveRefreshToken = values[2]
        prefs.oneDrivePkceCodeVerifier = values[3]
        prefs.oneDriveOAuthState = values[4]

        val uninitialized = lazy { prefs }
        assertTrue(currentCrashSanitizerSecrets(uninitialized).isEmpty())
        assertFalse(
            "asking for secrets must not force the lazy preferences",
            uninitialized.isInitialized()
        )

        val initialized = lazy { prefs }
        initialized.value
        assertEquals(values.toSet(), currentCrashSanitizerSecrets(initialized).toSet())
    }

    @Test
    fun diagnosticsSecretValuesIncludeAccountPiiAndSanitizerStripsBareValues() {
        val prefs = newPrefs()
        val displayName = "Sensitive Account Display Name 424242"
        val email = "sensitive.account@example.org"
        prefs.oneDriveAccountDisplayName = displayName
        prefs.oneDriveAccountEmail = email

        val secrets = prefs.diagnosticsSecretValues()
        assertTrue(
            "diagnostics secrets must include the account display name: $secrets",
            secrets.contains(displayName)
        )
        assertTrue(
            "diagnostics secrets must include the account email: $secrets",
            secrets.contains(email)
        )

        try {
            SafeCrashRecorder.setExtraSecretsProvider { prefs.diagnosticsSecretValues() }
            val sanitized = SafeCrashRecorder.sanitizeForDisplay(
                "diagnostic failure mentioning $displayName and $email"
            )
            assertFalse(
                "display text must not contain the bare display name: $sanitized",
                sanitized.contains(displayName)
            )
            assertFalse(
                "display text must not contain the bare email: $sanitized",
                sanitized.contains(email)
            )
            assertTrue(sanitized.contains("[REDACTED]"))
        } finally {
            SafeCrashRecorder.setExtraSecretsProvider(null)
        }
    }
}
