package io.github.lionelsy.zoteroreader.data.prefs

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupManager
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupPayload
import io.github.lionelsy.zoteroreader.data.backup.OneDriveConfigBackup
import io.github.lionelsy.zoteroreader.data.backup.PreferencesConfigBackup
import io.github.lionelsy.zoteroreader.data.backup.ZoteroConfigBackup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Behaviour of an [AppPreferences] built around the real startup orchestration and the real
 * [KeystoreSecretStore] over a temporary container file with a software AES key: configuration
 * backup, sign-out and clear-all must all work through the new container across app launches.
 */
class SecretStoreStartupPreferencesTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val strings = ResourceFileAppStrings()

    private val apiKey = "restored-api-key-秘密"
    private val refreshToken = "restored-refresh-token-秘密"

    private class SoftwareKeyProvider(
        private val key: SecretKey,
        private val hardwareStatus: SecretKeyHardwareStatus = SecretKeyHardwareStatus(
            insideSecureHardware = true,
            strongBoxBacked = false
        )
    ) : SecretKeyProvider {
        var deleteCalls = 0

        override fun loadOrCreateKey(): SecretKey = key

        override fun deleteKey(): Boolean {
            deleteCalls++
            return true
        }

        override fun containsKey(): Boolean = false

        override fun hardwareStatus(): SecretKeyHardwareStatus = hardwareStatus
    }

    private class NoLegacyReader : LegacySecretContainerReader {
        var readCalls = 0

        override fun exists(): Boolean = false

        override fun readKnownEntries(): Map<String, SecretEntry> {
            readCalls++
            throw AssertionError("legacy entries must not be read when the legacy container is absent")
        }
    }

    private class UntouchedMigrationTarget : SecretMigrationTarget {
        override fun exists(): Boolean = throw AssertionError("migration target must not be inspected")

        override fun readAllEntries(): Map<String, SecretEntry> =
            throw AssertionError("migration target must not be read")

        override fun writeEntriesAtomically(entries: Map<String, SecretEntry>) {
            throw AssertionError("migration target must not be written")
        }

        override fun deleteNewContainer(): Boolean =
            throw AssertionError("migration target must not be deleted")
    }

    private inner class Launch(
        private val generalStore: GeneralPrefsStore,
        val dir: File,
        val key: SecretKey
    ) {
        val legacyReader = NoLegacyReader()
        val newDestroyerCalls = intArrayOf(0)
        val legacyDestroyerCalls = intArrayOf(0)

        fun open(): AppPreferences {
            val file = newSecretContainerFile(dir)
            val startup = SecretStoreStartup(
                strings = strings,
                generalStore = generalStore,
                legacyReader = legacyReader,
                migrationTarget = UntouchedMigrationTarget(),
                legacyDestroyer = {
                    legacyDestroyerCalls[0] = legacyDestroyerCalls[0] + 1
                    ContainerDestruction(filesGone = true, keyDeleted = true)
                },
                newDestroyer = {
                    newDestroyerCalls[0] = newDestroyerCalls[0] + 1
                    destroySecretContainer(
                        AtomicFileContainerStorage(file),
                        SoftwareKeyProvider(key)
                    )
                },
                resetNewContainerFiles = { resetNewSecretContainerFiles(dir) },
                openNewStore = {
                    KeystoreSecretStore(
                        storage = AtomicFileContainerStorage(file),
                        keyProvider = SoftwareKeyProvider(key),
                        strings = strings
                    )
                },
                legacyArtifactsPresent = { false },
                delaysMs = emptyList(),
                sleep = {},
                recordNonFatal = { _, _ -> }
            )
            val result = startup.start()
            return AppPreferences(
                secretStore = result.secretStore,
                generalStore = generalStore,
                secureStorageError = result.error,
                initFailure = result.initFailure
            )
        }

        fun containerFile(): File = newSecretContainerFile(dir)
    }

    @Test
    fun configBackupSignOutAndClearAllRoundTripThroughTheNewContainer() {
        val generalStore = InMemoryGeneralPrefsStore()
        val dir = tempFolder.newFolder("no-backup-preferences")
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val firstLaunch = Launch(generalStore, dir, key)
        val prefs = firstLaunch.open()
        assertTrue("the new Keystore store must be persistent", prefs.isSecureStorageAvailable)
        assertNull(prefs.secureStorageError)

        val payload = ConfigBackupPayload(
            zotero = ZoteroConfigBackup(
                apiKey = apiKey,
                userId = "42",
                username = "researcher",
                readOnlyVerified = true
            ),
            oneDrive = OneDriveConfigBackup(
                clientId = "client-id",
                basePath = "Zotero/storage",
                refreshToken = refreshToken,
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

        val report = ConfigBackupManager.apply(prefs, payload, strings)

        assertTrue(report.restoredZotero)
        assertTrue(report.restoredOneDrive)
        assertTrue(report.restoredPreferences)
        assertEquals(apiKey, prefs.zoteroApiKey)
        assertEquals(refreshToken, prefs.oneDriveRefreshToken)
        assertNull("the short-lived token must be refreshed, not restored", prefs.oneDriveAccessToken)
        val bytes = firstLaunch.containerFile().readBytes()
        assertTrue("the new container must be on disk", bytes.isNotEmpty())
        assertFalse("the container must not leak the API key", containsUtf8(bytes, apiKey))
        assertFalse("the container must not leak the refresh token", containsUtf8(bytes, refreshToken))
        assertFalse("the container must not leak a credential key name", containsUtf8(bytes, "zotero_api_key"))

        // A later launch opens the same on-disk new container and sees the restored credentials.
        val secondLaunch = Launch(generalStore, dir, key)
        val reopened = secondLaunch.open()
        assertTrue(reopened.isSecureStorageAvailable)
        assertNull(reopened.secureStorageError)
        assertEquals(apiKey, reopened.zoteroApiKey)
        assertEquals(refreshToken, reopened.oneDriveRefreshToken)
        assertNull(reopened.oneDriveAccessToken)
        assertEquals("42", reopened.zoteroUserId)
        assertEquals("researcher", reopened.zoteroUsername)
        assertEquals("client-id", reopened.oneDriveClientId)
        assertEquals("user@example.com", reopened.oneDriveAccountEmail)
        assertEquals("Test User", reopened.oneDriveAccountDisplayName)
        assertEquals(123_456_789L, reopened.cacheLimitBytes)
        assertTrue(reopened.showAutoTags)
        assertTrue(reopened.pdfNightInvert)
        assertTrue(reopened.screenProtectionEnabled)

        // Signing out ends the OneDrive session and keeps the Zotero Key on the new container.
        assertEquals(CredentialRemoval.PERSISTED, reopened.signOutOneDriveSession())
        assertEquals("the Zotero Key belongs to the account, not the OneDrive session", apiKey, reopened.zoteroApiKey)
        assertNull(reopened.oneDriveAccessToken)
        assertNull(reopened.oneDriveRefreshToken)
        assertNull(reopened.oneDriveAccountEmail)
        assertNull(reopened.oneDriveAccountDisplayName)

        val thirdLaunch = Launch(generalStore, dir, key)
        val afterSignOut = thirdLaunch.open()
        assertEquals(apiKey, afterSignOut.zoteroApiKey)
        assertNull("the signed-out session must not come back", afterSignOut.oneDriveRefreshToken)
        assertNull(afterSignOut.oneDriveAccessToken)
        assertNull(afterSignOut.oneDriveAccountEmail)
        assertEquals("researcher", afterSignOut.zoteroUsername)

        // Clearing all data removes every credential but keeps the local UI preferences.
        val wipe = afterSignOut.clearAllSecrets()
        assertTrue("clear-all on a healthy new store succeeds", wipe.isSuccess)
        assertNull(afterSignOut.zoteroApiKey)
        assertNull(afterSignOut.oneDriveRefreshToken)
        assertNull(afterSignOut.oneDriveAccountEmail)
        assertFalse("the wipe must not claim the container was destroyed", wipe.diskContainerDeleted)
        assertEquals(0, thirdLaunch.newDestroyerCalls[0])
        assertEquals(0, thirdLaunch.legacyDestroyerCalls[0])
        assertEquals(0, thirdLaunch.legacyReader.readCalls)

        val fourthLaunch = Launch(generalStore, dir, key)
        val afterClear = fourthLaunch.open()
        assertTrue(afterClear.isSecureStorageAvailable)
        assertNull(afterClear.secureStorageError)
        assertNull(afterClear.zoteroApiKey)
        assertNull(afterClear.oneDriveRefreshToken)
        assertNull(afterClear.oneDriveAccountEmail)
        assertNull(afterClear.zoteroUserId)
        assertEquals(123_456_789L, afterClear.cacheLimitBytes)
        assertTrue(afterClear.showAutoTags)
        assertTrue(afterClear.pdfNightInvert)
        assertTrue(afterClear.screenProtectionEnabled)
        assertNotNull(afterClear.settingsFlow.value)
        assertFalse(afterClear.settingsFlow.value.hasZoteroApiKey)
        assertFalse(afterClear.settingsFlow.value.hasOneDriveToken)
        assertEquals(0, fourthLaunch.legacyReader.readCalls)
    }

    @Test
    fun replayingSnapshotFromBeforeSignOutOrCredentialClearCannotRestoreSecrets() {
        val signOutGeneral = InMemoryGeneralPrefsStore()
        val signOutDir = tempFolder.newFolder("replay-sign-out")
        val signOutKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val signOutLaunch = Launch(signOutGeneral, signOutDir, signOutKey)
        val signOutPrefs = signOutLaunch.open()
        signOutPrefs.zoteroApiKey = apiKey
        signOutPrefs.oneDriveRefreshToken = refreshToken
        val beforeSignOut = signOutLaunch.containerFile().readBytes()
        signOutPrefs.clearOneDriveSession()
        assertEquals(apiKey, signOutPrefs.zoteroApiKey)
        assertNull(signOutPrefs.oneDriveRefreshToken)

        signOutLaunch.containerFile().writeBytes(beforeSignOut)
        val afterSignOutReplay = Launch(signOutGeneral, signOutDir, signOutKey).open()
        assertTrue(afterSignOutReplay.isSecureStorageAvailable)
        assertNull("a replayed snapshot must not restore a signed-out token", afterSignOutReplay.oneDriveRefreshToken)

        val clearGeneral = InMemoryGeneralPrefsStore()
        val clearDir = tempFolder.newFolder("replay-credential-clear")
        val clearKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val clearLaunch = Launch(clearGeneral, clearDir, clearKey)
        val clearPrefs = clearLaunch.open()
        clearPrefs.zoteroApiKey = apiKey
        val beforeClear = clearLaunch.containerFile().readBytes()
        clearPrefs.clearZoteroCredentials()
        assertNull(clearPrefs.zoteroApiKey)

        clearLaunch.containerFile().writeBytes(beforeClear)
        val afterClearReplay = Launch(clearGeneral, clearDir, clearKey).open()
        assertTrue(afterClearReplay.isSecureStorageAvailable)
        assertNull("a replayed snapshot must not restore a cleared API key", afterClearReplay.zoteroApiKey)
    }

    private fun containsUtf8(haystack: ByteArray, text: String): Boolean {
        val needle = text.toByteArray(Charsets.UTF_8)
        if (needle.isEmpty()) return true
        if (needle.size > haystack.size) return false
        outer@ for (start in 0..haystack.size - needle.size) {
            for (offset in needle.indices) {
                if (haystack[start + offset] != needle[offset]) continue@outer
            }
            return true
        }
        return false
    }
}
