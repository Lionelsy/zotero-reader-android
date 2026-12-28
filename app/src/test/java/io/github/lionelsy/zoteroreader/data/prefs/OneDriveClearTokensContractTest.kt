package io.github.lionelsy.zoteroreader.data.prefs

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Token-only cleanup contract: pins exactly the token half of `clearOneDriveSession()`'s removal
 * set (7 secret keys: the 5 token/identity keys plus scope status and session commit id, and the
 * 3 legacy plaintext general keys) as cleared, the secret revision as advancing, a snapshot as
 * published, and the pending re-authorization (PKCE + sign-in attempt + Client ID + base path)
 * and issued Client ID as surviving untouched. `clearOneDriveSession()` additionally removes the
 * issued Client ID, the pending commit control keys and the PKCE/attempt bookkeeping.
 */
class OneDriveClearTokensContractTest {

    private val strings = ResourceFileAppStrings()
    private val now = 1_700_000_000_000L

    private val expectedTokenSecretKeys = setOf(
        AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN,
        AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN,
        AppPreferences.SECRET_ONEDRIVE_TOKEN_EXPIRES_AT,
        AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL,
        AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME,
        AppPreferences.SECRET_ONEDRIVE_SCOPE_STATUS,
        AppPreferences.SECRET_ONEDRIVE_SESSION_COMMIT_ID
    )

    private val expectedLegacyGeneralKeys = setOf(
        AppPreferences.KEY_ONEDRIVE_ACCOUNT_EMAIL,
        AppPreferences.KEY_ONEDRIVE_ACCOUNT_DISPLAY_NAME,
        AppPreferences.KEY_ONEDRIVE_SCOPE_STATUS
    )

    private val expectedPkceAndAttemptSecretKeys = setOf(
        AppPreferences.SECRET_ONEDRIVE_SIGN_IN_ATTEMPT_AT,
        AppPreferences.SECRET_ONEDRIVE_PKCE_VERIFIER,
        AppPreferences.SECRET_ONEDRIVE_OAUTH_STATE,
        AppPreferences.SECRET_ONEDRIVE_OAUTH_STATE_CREATED_AT
    )

    @Test
    fun clearOneDriveTokens_clearsOnlyTokensLegacyKeysAndKeepsPendingPkceAndSignInAttempt() {
        val fixture = newSeededFixture()
        val prefs = fixture.prefs
        assertTrue("precondition: signed-in snapshot", prefs.settingsFlow.value.hasOneDriveToken)
        assertEquals(OneDriveScopeStatus.VERIFIED_READ_ONLY, prefs.settingsFlow.value.oneDriveScopeStatus)

        fixture.fake.clearLogs()
        fixture.general.removedKeys.clear()
        val revisionBefore = prefs.secretRevision

        prefs.clearOneDriveTokens()

        assertEquals(
            "clearOneDriveTokens must remove exactly the 7 token/metadata secret keys",
            expectedTokenSecretKeys,
            fixture.fake.removeKeyCalls.flatten().toSet()
        )
        assertEquals(
            "clearOneDriveTokens must remove exactly the 3 legacy plaintext general keys",
            expectedLegacyGeneralKeys,
            fixture.general.removedKeys.toSet()
        )

        assertNull(prefs.oneDriveAccessToken)
        assertNull(prefs.oneDriveRefreshToken)
        assertEquals(0L, prefs.oneDriveTokenExpiresAt)
        assertNull(prefs.oneDriveAccountEmail)
        assertNull(prefs.oneDriveAccountDisplayName)
        assertEquals(OneDriveScopeStatus.UNVERIFIED, prefs.oneDriveScopeStatus)
        assertNull(fixture.general.getString(AppPreferences.KEY_ONEDRIVE_ACCOUNT_EMAIL))
        assertNull(fixture.general.getString(AppPreferences.KEY_ONEDRIVE_ACCOUNT_DISPLAY_NAME))
        assertNull(fixture.general.getString(AppPreferences.KEY_ONEDRIVE_SCOPE_STATUS))

        // Pending re-authorization state and non-token preferences survive.
        assertEquals("verifier-value", prefs.oneDrivePkceCodeVerifier)
        assertEquals("state-value", prefs.oneDriveOAuthState)
        assertEquals(now, prefs.oneDriveOAuthStateCreatedAt)
        assertEquals(now, prefs.oneDriveSignInAttemptAt)
        assertEquals("client-a", prefs.oneDriveClientId)
        assertEquals("client-a", prefs.oneDriveIssuedClientId)
        assertEquals("Zotero/Custom", prefs.oneDriveBasePath)

        assertTrue("a secret mutation must advance secretRevision", prefs.secretRevision > revisionBefore)

        val snapshot = prefs.settingsFlow.value
        assertFalse("the published snapshot must no longer report a token", snapshot.hasOneDriveToken)
        assertEquals(OneDriveScopeStatus.UNVERIFIED, snapshot.oneDriveScopeStatus)
        assertNull(snapshot.oneDriveAccountEmail)
        assertNull(snapshot.oneDriveAccountDisplayName)
        assertEquals("client-a", snapshot.oneDriveClientId)
        assertEquals("Zotero/Custom", snapshot.oneDriveBasePath)
    }

    @Test
    fun clearOneDriveTokens_clearsTheSameTokenHalfAsClearOneDriveSession() {
        val tokenFixture = newSeededFixture()
        val sessionFixture = newSeededFixture()
        tokenFixture.fake.clearLogs()
        tokenFixture.general.removedKeys.clear()
        sessionFixture.fake.clearLogs()
        sessionFixture.general.removedKeys.clear()

        tokenFixture.prefs.clearOneDriveTokens()
        sessionFixture.prefs.clearOneDriveSession()

        val tokenSecretRemoved = tokenFixture.fake.removeKeyCalls.flatten().toSet()
        val sessionSecretRemoved = sessionFixture.fake.removeKeyCalls.flatten().toSet()
        val tokenGeneralRemoved = tokenFixture.general.removedKeys.toSet()
        val sessionGeneralRemoved = sessionFixture.general.removedKeys.toSet()

        assertEquals(expectedTokenSecretKeys, tokenSecretRemoved)
        assertEquals(expectedLegacyGeneralKeys, tokenGeneralRemoved)
        assertEquals(
            "clearOneDriveSession removes the token half plus exactly the PKCE/attempt bookkeeping",
            expectedTokenSecretKeys,
            sessionSecretRemoved - expectedPkceAndAttemptSecretKeys
        )
        assertEquals(
            "the only difference must be the 4 PKCE/attempt secret keys",
            expectedPkceAndAttemptSecretKeys,
            sessionSecretRemoved - tokenSecretRemoved
        )
        assertEquals(
            "clearOneDriveTokens removes the 3 legacy plaintext general keys; clearOneDriveSession also drops the issued Client ID",
            expectedLegacyGeneralKeys + AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID,
            sessionGeneralRemoved
        )

        // Observable difference: only clearOneDriveSession also drops the pending sign-in state.
        assertEquals("verifier-value", tokenFixture.prefs.oneDrivePkceCodeVerifier)
        assertEquals("state-value", tokenFixture.prefs.oneDriveOAuthState)
        assertEquals(now, tokenFixture.prefs.oneDriveOAuthStateCreatedAt)
        assertEquals(now, tokenFixture.prefs.oneDriveSignInAttemptAt)
        assertEquals("client-a", tokenFixture.prefs.oneDriveIssuedClientId)
        assertNull(sessionFixture.prefs.oneDrivePkceCodeVerifier)
        assertNull(sessionFixture.prefs.oneDriveOAuthState)
        assertEquals(0L, sessionFixture.prefs.oneDriveOAuthStateCreatedAt)
        assertEquals(0L, sessionFixture.prefs.oneDriveSignInAttemptAt)
        assertNotNull(tokenFixture.prefs.oneDriveClientId)
        assertNull(sessionFixture.prefs.oneDriveIssuedClientId)
    }

    private fun newSeededFixture(): ClearTokensFixture {
        val fake = PersistentFakeSecretStore(strings)
        val general = KeyRecordingGeneralPrefsStore()
        val prefs = AppPreferences.createForTesting(
            secretStore = fake,
            generalStore = general,
            strings = strings
        )
        prefs.oneDriveClientId = "client-a"
        prefs.oneDriveBasePath = "Zotero/Custom"
        prefs.oneDriveIssuedClientId = "client-a"
        prefs.oneDriveAccessToken = "access-token"
        prefs.oneDriveRefreshToken = "refresh-token"
        prefs.oneDriveTokenExpiresAt = now + 3_600_000L
        prefs.oneDriveAccountEmail = "user@example.com"
        prefs.oneDriveAccountDisplayName = "User Name"
        prefs.oneDriveScopeStatus = OneDriveScopeStatus.VERIFIED_READ_ONLY
        prefs.oneDrivePkceCodeVerifier = "verifier-value"
        prefs.oneDriveOAuthState = "state-value"
        prefs.oneDriveOAuthStateCreatedAt = now
        prefs.oneDriveSignInAttemptAt = now
        // Legacy plaintext copies left by pre-migration versions.
        general.putString(AppPreferences.KEY_ONEDRIVE_ACCOUNT_EMAIL, "legacy@example.com")
        general.putString(AppPreferences.KEY_ONEDRIVE_ACCOUNT_DISPLAY_NAME, "Legacy Name")
        general.putString(
            AppPreferences.KEY_ONEDRIVE_SCOPE_STATUS,
            OneDriveScopeStatus.VERIFIED_READ_ONLY.persistedValue
        )
        return ClearTokensFixture(fake, general, prefs)
    }
}

private class ClearTokensFixture(
    val fake: PersistentFakeSecretStore,
    val general: KeyRecordingGeneralPrefsStore,
    val prefs: AppPreferences
)

private class KeyRecordingGeneralPrefsStore(
    private val base: GeneralPrefsStore = InMemoryGeneralPrefsStore()
) : GeneralPrefsStore {
    val removedKeys: MutableList<String> = mutableListOf()

    override fun getString(key: String): String? = base.getString(key)

    override fun putString(key: String, value: String?) = base.putString(key, value)

    override fun getLong(key: String, defaultValue: Long): Long = base.getLong(key, defaultValue)

    override fun putLong(key: String, value: Long) = base.putLong(key, value)

    override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
        base.getBoolean(key, defaultValue)

    override fun putBoolean(key: String, value: Boolean) = base.putBoolean(key, value)

    override fun removeKeys(vararg keys: String) {
        removedKeys.addAll(keys)
        base.removeKeys(*keys)
    }
}
