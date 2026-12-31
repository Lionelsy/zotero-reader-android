package io.github.lionelsy.zoteroreader.data.backup

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.CredentialResilienceBridge
import io.github.lionelsy.zoteroreader.data.prefs.GeneralPrefsStore
import io.github.lionelsy.zoteroreader.data.prefs.InMemoryGeneralPrefsStore
import io.github.lionelsy.zoteroreader.data.prefs.PersistentFakeSecretStore
import io.github.lionelsy.zoteroreader.domain.reading.PdfPaperTint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behaviour of importing backups written by older releases that still carried the removed display
 * protection preference. The field is unknown to the current payload class and must be dropped
 * silently; the rest of the configuration must restore exactly as before.
 */
class ConfigBackupLegacyBackupTest {

    private val strings = ResourceFileAppStrings()
    private val passphrase = "correct horse battery staple".toCharArray()
    private val legacyKey = "screen_protection_enabled"

    private class RecordingGeneralPrefsStore : GeneralPrefsStore {
        private val base = InMemoryGeneralPrefsStore()

        val stringWrites = mutableListOf<Pair<String, String?>>()
        val longWrites = mutableListOf<Pair<String, Long>>()
        val booleanWrites = mutableListOf<Pair<String, Boolean>>()
        val booleanReads = mutableListOf<String>()
        val removedKeySets = mutableListOf<List<String>>()

        fun seedBoolean(key: String, value: Boolean) = base.putBoolean(key, value)
        fun seedString(key: String, value: String) = base.putString(key, value)

        override fun getString(key: String): String? = base.getString(key)

        override fun putString(key: String, value: String?) {
            stringWrites += key to value
            base.putString(key, value)
        }

        override fun getLong(key: String, defaultValue: Long): Long =
            base.getLong(key, defaultValue)

        override fun putLong(key: String, value: Long) {
            longWrites += key to value
            base.putLong(key, value)
        }

        override fun getBoolean(key: String, defaultValue: Boolean): Boolean {
            booleanReads += key
            return base.getBoolean(key, defaultValue)
        }

        override fun putBoolean(key: String, value: Boolean) {
            booleanWrites += key to value
            base.putBoolean(key, value)
        }

        override fun removeKeys(vararg keys: String) {
            removedKeySets += keys.toList()
            base.removeKeys(*keys)
        }
    }

    private data class Applied(
        val payload: ConfigBackupPayload,
        val prefs: AppPreferences,
        val generalStore: RecordingGeneralPrefsStore,
        val report: ConfigBackupApplyReport
    )

    private fun decode(json: String): ConfigBackupPayload {
        val encrypted = ConfigBackupCrypto.encrypt(
            json.toByteArray(Charsets.UTF_8),
            passphrase,
            strings
        )
        return ConfigBackupManager.decode(encrypted, passphrase, strings)
    }

    private fun decodeAndApply(
        json: String,
        generalStore: RecordingGeneralPrefsStore = RecordingGeneralPrefsStore()
    ): Applied {
        val payload = decode(json)
        val plan = ConfigBackupManager.planImport(
            currentUserId = null,
            currentUsername = null,
            payload = payload,
            strings = strings
        )
        assertTrue(plan.restoresZotero)
        assertTrue(plan.restoresOneDrive)
        assertTrue(plan.restoresPreferences)
        val prefs = AppPreferences.createForTesting(
            secretStore = PersistentFakeSecretStore(strings),
            generalStore = generalStore,
            strings = strings
        )
        val report = ConfigBackupManager.apply(prefs, payload, strings)
        assertTrue(
            "every credential write of the import must be persisted",
            CredentialResilienceBridge.allCredentialWritesPersisted(prefs)
        )
        return Applied(payload, prefs, generalStore, report)
    }

    @Test
    fun legacyVersionOneAndVersionTwoBackupsIgnoreRemovedProtectionFieldAndRestoreEverythingElse() {
        val versionOne = decodeAndApply(legacyVersionOneJson(protection = true))
        assertTrue(versionOne.report.restoredZotero)
        assertTrue(versionOne.report.restoredOneDrive)
        assertTrue(versionOne.report.restoredPreferences)
        assertEquals("legacy-zotero-key", versionOne.prefs.zoteroApiKey)
        assertEquals("12345", versionOne.prefs.zoteroUserId)
        assertEquals("legacy-user", versionOne.prefs.zoteroUsername)
        assertEquals("legacy-refresh-token", versionOne.prefs.oneDriveRefreshToken)
        assertEquals("00000000-0000-0000-0000-000000000001", versionOne.prefs.oneDriveClientId)
        assertEquals("legacy@example.com", versionOne.prefs.oneDriveAccountEmail)
        assertEquals("Legacy User", versionOne.prefs.oneDriveAccountDisplayName)
        assertEquals(123_456_789L, versionOne.prefs.cacheLimitBytes)
        assertTrue(versionOne.prefs.showAutoTags)
        assertTrue(versionOne.prefs.pdfNightInvert)
        assertEquals(PdfPaperTint.NIGHT, versionOne.prefs.pdfPaperTint)

        val versionTwo = decodeAndApply(legacyVersionTwoJson(protection = true))
        assertTrue(versionTwo.report.restoredZotero)
        assertTrue(versionTwo.report.restoredOneDrive)
        assertTrue(versionTwo.report.restoredPreferences)
        assertEquals("legacy-zotero-key", versionTwo.prefs.zoteroApiKey)
        assertEquals("legacy-refresh-token", versionTwo.prefs.oneDriveRefreshToken)
        assertEquals("legacy@example.com", versionTwo.prefs.oneDriveAccountEmail)
        assertEquals("Legacy User", versionTwo.prefs.oneDriveAccountDisplayName)
        assertEquals(268_435_456L, versionTwo.prefs.cacheLimitBytes)
        assertTrue(versionTwo.prefs.showAutoTags)
        assertEquals(PdfPaperTint.SOFT_GRAY, versionTwo.prefs.pdfPaperTint)
        assertFalse(versionTwo.prefs.pdfNightInvert)
        assertTrue(versionTwo.prefs.pdfKeepScreenOn)
        assertFalse(versionTwo.prefs.pdfSmartFitEnabled)
    }

    @Test
    fun legacyProtectionFieldNeverWritesTheOldGeneralPreferenceKey() {
        listOf(
            legacyVersionOneJson(protection = true),
            legacyVersionOneJson(protection = false),
            legacyVersionTwoJson(protection = true),
            legacyVersionTwoJson(protection = false)
        ).forEach { json ->
            val applied = decodeAndApply(json)
            val store = applied.generalStore
            assertTrue(
                "import must not write the removed boolean preference",
                store.booleanWrites.none { it.first == legacyKey }
            )
            assertTrue(
                "import must not write the removed key as a string",
                store.stringWrites.none { it.first == legacyKey }
            )
            assertTrue(
                "import must not write the removed key as a long",
                store.longWrites.none { it.first == legacyKey }
            )
            assertTrue(
                "import must not touch the removed key through removeKeys",
                store.removedKeySets.none { legacyKey in it }
            )
            assertTrue(
                "construction must not read the removed key",
                legacyKey !in store.booleanReads
            )
            assertFalse(store.getBoolean(legacyKey, false))
            // The rest of the backup really was applied, so the assertions above are not vacuous.
            assertTrue(applied.report.restoredPreferences)
            assertEquals(
                applied.payload.preferences?.cacheLimitBytes,
                applied.prefs.cacheLimitBytes
            )
            assertEquals(
                applied.payload.preferences?.showAutoTags,
                applied.prefs.showAutoTags
            )
            assertEquals("legacy-zotero-key", applied.prefs.zoteroApiKey)
            assertNotNull(applied.prefs.pdfPaperTint)
            applied.payload.preferences?.pdfKeepScreenOn?.let {
                assertEquals(it, applied.prefs.pdfKeepScreenOn)
            }
            applied.payload.preferences?.pdfSmartFitEnabled?.let {
                assertEquals(it, applied.prefs.pdfSmartFitEnabled)
            }
        }
    }

    @Test
    fun newExportsNeverContainTheRemovedProtectionField() {
        val prefs = AppPreferences.createForTesting(strings = strings)
        prefs.cacheLimitBytes = 512L * 1024L * 1024L
        prefs.showAutoTags = true
        prefs.pdfPaperTint = PdfPaperTint.SOFT_GRAY
        prefs.pdfKeepScreenOn = true
        prefs.pdfSmartFitEnabled = false

        val payload = ConfigBackupManager.capture(prefs)
        val preferences = payload.preferences
        assertNotNull(preferences)
        val declaredFields = PreferencesConfigBackup::class.java.declaredFields.map { it.name }
        assertFalse(
            "the export payload class must not declare the removed property",
            declaredFields.contains("screenProtectionEnabled")
        )
        assertFalse(
            "captured preferences must not serialize the removed property",
            payload.toString().contains("screenProtectionEnabled")
        )

        val encrypted = ConfigBackupManager.encode(payload, passphrase, strings)
        val plaintext = ConfigBackupCrypto.decrypt(encrypted, passphrase, strings)
        val json = try {
            plaintext.toString(Charsets.UTF_8)
        } finally {
            plaintext.fill(0)
        }
        assertFalse(
            "new export ciphertext must not carry the removed key",
            json.contains("screenProtectionEnabled")
        )
        assertTrue(json.contains("\"cacheLimitBytes\""))
        assertTrue(json.contains("\"pdfPaperTint\""))

        val decoded = ConfigBackupManager.decode(encrypted, passphrase, strings)
        assertEquals(payload, decoded)
        assertEquals(512L * 1024L * 1024L, decoded.preferences?.cacheLimitBytes)
        assertEquals("SOFT_GRAY", decoded.preferences?.pdfPaperTint)
        assertEquals(true, decoded.preferences?.pdfKeepScreenOn)
        assertEquals(false, decoded.preferences?.pdfSmartFitEnabled)
    }

    private fun legacyVersionOneJson(protection: Boolean): String = """
        {
          "schemaVersion": 1,
          "exportedAtEpochMillis": 1700000000000,
          "appPackage": "io.github.lionelsy.zoteroreader",
          "zotero": {
            "apiKey": "legacy-zotero-key",
            "userId": "12345",
            "username": "legacy-user",
            "readOnlyVerified": true
          },
          "oneDrive": {
            "clientId": "00000000-0000-0000-0000-000000000001",
            "basePath": "Zotero/storage",
            "refreshToken": "legacy-refresh-token",
            "accountEmail": "legacy@example.com",
            "accountDisplayName": "Legacy User"
          },
          "preferences": {
            "cacheLimitBytes": 123456789,
            "showAutoTags": true,
            "pdfNightInvert": true,
            "screenProtectionEnabled": $protection
          }
        }
    """.trimIndent()

    private fun legacyVersionTwoJson(protection: Boolean): String = """
        {
          "schemaVersion": 2,
          "exportedAtEpochMillis": 1700000000000,
          "appPackage": "io.github.lionelsy.zoteroreader",
          "zotero": {
            "apiKey": "legacy-zotero-key",
            "userId": "12345",
            "username": "legacy-user",
            "readOnlyVerified": true
          },
          "oneDrive": {
            "clientId": "00000000-0000-0000-0000-000000000001",
            "basePath": "Zotero/storage",
            "refreshToken": "legacy-refresh-token",
            "accountEmail": "legacy@example.com",
            "accountDisplayName": "Legacy User"
          },
          "preferences": {
            "cacheLimitBytes": 268435456,
            "showAutoTags": true,
            "pdfNightInvert": false,
            "screenProtectionEnabled": $protection,
            "pdfPaperTint": "SOFT_GRAY",
            "pdfKeepScreenOn": true,
            "pdfSmartFitEnabled": false
          }
        }
    """.trimIndent()
}
