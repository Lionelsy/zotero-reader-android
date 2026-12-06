package io.github.lionelsy.zoteroreader.data.backup

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.OneDriveScopeStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigBackupTest {

    private val strings = ResourceFileAppStrings()
    private val passphrase = "correct horse battery staple".toCharArray()

    @Test
    fun encryptedBackup_roundTripsWithoutLeakingSecrets() {
        val encrypted = ConfigBackupManager.encode(samplePayload(), passphrase, strings)

        val raw = String(encrypted, Charsets.ISO_8859_1)
        assertFalse("plaintext API Key must not appear in the container", raw.contains("zotero-secret"))
        assertFalse("plaintext refresh token must not appear", raw.contains("refresh-secret"))

        val decoded = ConfigBackupManager.decode(encrypted, passphrase, strings)
        assertEquals("zotero-secret", decoded.zotero?.apiKey)
        assertEquals("refresh-secret", decoded.oneDrive?.refreshToken)
        assertEquals("Zotero/storage", decoded.oneDrive?.basePath)
        assertEquals(123_456_789L, decoded.preferences?.cacheLimitBytes)
    }

    @Test
    fun wrongPassphraseAndTamperingAreRejectedBeforeJsonParsing() {
        val encrypted = ConfigBackupManager.encode(samplePayload(), passphrase, strings)

        assertThrows(ConfigBackupException::class.java) {
            ConfigBackupManager.decode(encrypted, "wrong password".toCharArray(), strings)
        }

        val tampered = encrypted.copyOf()
        tampered[tampered.lastIndex] = (tampered.last().toInt() xor 0x01).toByte()
        assertThrows(ConfigBackupException::class.java) {
            ConfigBackupManager.decode(tampered, passphrase, strings)
        }
    }

    @Test
    fun shortPassphraseIsRejected() {
        assertThrows(ConfigBackupException::class.java) {
            ConfigBackupManager.encode(samplePayload(), "short".toCharArray(), strings)
        }
    }

    @Test
    fun apply_restoresCredentialsAndDropsTheOldAccessToken() {
        val prefs = AppPreferences.createForTesting(strings = ResourceFileAppStrings())
        prefs.oneDriveAccessToken = "old-access"
        prefs.oneDriveRefreshToken = "old-refresh"
        prefs.oneDriveTokenExpiresAt = 999L

        val report = ConfigBackupManager.apply(prefs, samplePayload(), strings)

        assertTrue(report.restoredZotero)
        assertTrue(report.restoredOneDrive)
        assertTrue(report.restoredPreferences)
        assertEquals("zotero-secret", prefs.zoteroApiKey)
        assertEquals("12345", prefs.zoteroUserId)
        assertEquals("test-user", prefs.zoteroUsername)
        assertTrue(prefs.zoteroReadOnlyVerified)
        assertEquals("00000000-0000-0000-0000-000000000001", prefs.oneDriveClientId)
        assertEquals("refresh-secret", prefs.oneDriveRefreshToken)
        assertNull("the short-lived token must be refreshed, not restored", prefs.oneDriveAccessToken)
        assertEquals(0L, prefs.oneDriveTokenExpiresAt)
        assertEquals(OneDriveScopeStatus.UNVERIFIED, prefs.oneDriveScopeStatus)
        assertEquals("user@example.com", prefs.oneDriveAccountEmail)
        assertEquals("Test User", prefs.oneDriveAccountDisplayName)
        assertEquals(123_456_789L, prefs.cacheLimitBytes)
        assertTrue(prefs.showAutoTags)
        assertTrue(prefs.pdfNightInvert)
        assertTrue(prefs.screenProtectionEnabled)
    }

    @Test
    fun apply_rejectsABackupFromAnotherPackage() {
        val prefs = AppPreferences.createForTesting(strings = ResourceFileAppStrings())
        assertThrows(ConfigBackupException::class.java) {
            ConfigBackupManager.apply(
                prefs,
                samplePayload().copy(appPackage = "com.example.other"),
                strings
            )
        }
    }

    @Test
    fun apply_signedOutBackupDoesNotChangeALiveOneDriveSession() {
        val prefs = AppPreferences.createForTesting(strings = ResourceFileAppStrings())
        prefs.oneDriveClientId = "current-client"
        prefs.oneDriveRefreshToken = "current-refresh"

        ConfigBackupManager.apply(
            prefs,
            samplePayload().copy(
                oneDrive = OneDriveConfigBackup(
                    clientId = "backup-client",
                    basePath = "Other/storage",
                    refreshToken = null
                )
            ),
            strings
        )

        assertEquals("current-client", prefs.oneDriveClientId)
        assertEquals("Zotero/storage", prefs.oneDriveBasePath)
        assertEquals("current-refresh", prefs.oneDriveRefreshToken)
    }

    @Test
    fun capture_keepsTheRefreshTokenButNeverTheAccessToken() {
        val prefs = AppPreferences.createForTesting(strings = ResourceFileAppStrings())
        prefs.zoteroApiKey = "zotero-secret"
        prefs.oneDriveClientId = "00000000-0000-0000-0000-000000000001"
        prefs.oneDriveAccessToken = "short-lived-access"
        prefs.oneDriveRefreshToken = "refresh-secret"

        val payload = ConfigBackupManager.capture(prefs)

        assertEquals("refresh-secret", payload.oneDrive?.refreshToken)
        assertEquals("zotero-secret", payload.zotero?.apiKey)
        // The payload type has no access-token field; the encoded backup is checked separately.
        val encoded = ConfigBackupManager.encode(payload, passphrase, strings)
        val raw = String(encoded, Charsets.ISO_8859_1)
        assertFalse(raw.contains("short-lived-access"))
    }

    @Test
    fun backupIsRejectedWhenTheBasePathWouldBreakTheGraphEncoder() {
        // A restored path with a traversal segment used to be accepted and only failed later on
        // every Graph resolve, leaving the imported configuration unable to find any file.
        val traversal = samplePayload().let {
            it.copy(oneDrive = it.oneDrive?.copy(basePath = "Zotero/../escape"))
        }
        assertThrows(ConfigBackupException::class.java) {
            ConfigBackupManager.encode(traversal, passphrase, strings)
        }

        val windowsSeparator = samplePayload().let {
            it.copy(oneDrive = it.oneDrive?.copy(basePath = "Zotero\\storage"))
        }
        assertThrows(ConfigBackupException::class.java) {
            ConfigBackupManager.encode(windowsSeparator, passphrase, strings)
        }

        // A refresh token is useless without a path: the restore would persist an empty base path.
        val empty = samplePayload().let {
            it.copy(oneDrive = it.oneDrive?.copy(basePath = ""))
        }
        assertThrows(ConfigBackupException::class.java) {
            ConfigBackupManager.encode(empty, passphrase, strings)
        }
    }

    private fun samplePayload() = ConfigBackupPayload(
        schemaVersion = ConfigBackupManager.SCHEMA_VERSION,
        exportedAtEpochMillis = 1_700_000_000_000L,
        appPackage = ConfigBackupManager.APP_PACKAGE,
        zotero = ZoteroConfigBackup(
            apiKey = "zotero-secret",
            userId = "12345",
            username = "test-user",
            readOnlyVerified = true
        ),
        oneDrive = OneDriveConfigBackup(
            clientId = "00000000-0000-0000-0000-000000000001",
            basePath = "Zotero/storage",
            refreshToken = "refresh-secret",
            accountEmail = "user@example.com",
            accountDisplayName = "Test User"
        ),
        preferences = PreferencesConfigBackup(
            cacheLimitBytes = 123_456_789L,
            showAutoTags = true,
            pdfNightInvert = true,
            screenProtectionEnabled = true
        )
    )
}
