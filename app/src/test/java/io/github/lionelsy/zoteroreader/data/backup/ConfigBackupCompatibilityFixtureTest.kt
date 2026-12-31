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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Compatibility fixture for configuration backups: version 1 and version 2 payloads keep restoring
 * the frozen paper-tint names, the legacy night-invert flag and the declared preference fields,
 * and a captured export serializes to the exact frozen plaintext JSON.
 */
class ConfigBackupCompatibilityFixtureTest {

    private val strings = ResourceFileAppStrings()
    private val passphrase = "correct horse battery staple".toCharArray()

    private data class Applied(
        val prefs: AppPreferences,
        val generalStore: GeneralPrefsStore,
        val report: ConfigBackupApplyReport
    )

    private class RecordingGeneralPrefsStore(
        private val base: InMemoryGeneralPrefsStore
    ) : GeneralPrefsStore {
        val stringWrites = mutableListOf<Pair<String, String?>>()
        val booleanWrites = mutableListOf<Pair<String, Boolean>>()

        override fun getString(key: String): String? = base.getString(key)

        override fun putString(key: String, value: String?) {
            stringWrites += key to value
            base.putString(key, value)
        }

        override fun getLong(key: String, defaultValue: Long): Long =
            base.getLong(key, defaultValue)

        override fun putLong(key: String, value: Long) {
            base.putLong(key, value)
        }

        override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
            base.getBoolean(key, defaultValue)

        override fun putBoolean(key: String, value: Boolean) {
            booleanWrites += key to value
            base.putBoolean(key, value)
        }

        override fun removeKeys(vararg keys: String) {
            base.removeKeys(*keys)
        }
    }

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
        generalStore: GeneralPrefsStore = InMemoryGeneralPrefsStore()
    ): Applied {
        val payload = decode(json)
        val plan = ConfigBackupManager.planImport(
            currentUserId = null,
            currentUsername = null,
            payload = payload,
            strings = strings
        )
        assertTrue("the backup carries a preferences section", plan.restoresPreferences)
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
        return Applied(prefs, generalStore, report)
    }

    private fun plaintextOf(payload: ConfigBackupPayload): String =
        ConfigBackupCrypto.decrypt(
            ConfigBackupManager.encode(payload, passphrase, strings),
            passphrase,
            strings
        ).toString(Charsets.UTF_8)

    private fun versionOneTintBackup(tintName: String, nightInvert: Boolean): String = """
        {
          "schemaVersion": 1,
          "exportedAtEpochMillis": 1700000000000,
          "appPackage": "io.github.lionelsy.zoteroreader",
          "preferences": {
            "cacheLimitBytes": 123456789,
            "showAutoTags": true,
            "pdfNightInvert": $nightInvert,
            "pdfPaperTint": "$tintName"
          }
        }
    """.trimIndent()

    private fun versionTwoTintBackup(tintName: String, nightInvert: Boolean): String = """
        {
          "schemaVersion": 2,
          "exportedAtEpochMillis": 1700000000000,
          "appPackage": "io.github.lionelsy.zoteroreader",
          "preferences": {
            "cacheLimitBytes": 268435456,
            "showAutoTags": true,
            "pdfNightInvert": $nightInvert,
            "pdfPaperTint": "$tintName",
            "pdfKeepScreenOn": true,
            "pdfSmartFitEnabled": false
          }
        }
    """.trimIndent()

    private fun legacyNightInvertOnlyBackup(nightInvert: Boolean): String = """
        {
          "schemaVersion": 1,
          "exportedAtEpochMillis": 1700000000000,
          "appPackage": "io.github.lionelsy.zoteroreader",
          "preferences": {
            "pdfNightInvert": $nightInvert
          }
        }
    """.trimIndent()

    private fun cacheLimitOnlyBackup(cacheLimitBytes: Long): String = """
        {
          "schemaVersion": 2,
          "exportedAtEpochMillis": 1700000000000,
          "appPackage": "io.github.lionelsy.zoteroreader",
          "preferences": {
            "cacheLimitBytes": $cacheLimitBytes
          }
        }
    """.trimIndent()

    private fun storedTintBackup(tintName: String): String = """
        {
          "schemaVersion": 2,
          "exportedAtEpochMillis": 1700000000000,
          "appPackage": "io.github.lionelsy.zoteroreader",
          "preferences": {
            "pdfPaperTint": "$tintName"
          }
        }
    """.trimIndent()

    private fun backupJson(schemaVersion: Int, preferencesBody: String): String = """
        {
          "schemaVersion": $schemaVersion,
          "exportedAtEpochMillis": 1700000000000,
          "appPackage": "io.github.lionelsy.zoteroreader",
          "preferences": {
            $preferencesBody
          }
        }
    """.trimIndent()

    private val frozenExportJson =
        """{"schemaVersion":2,"exportedAtEpochMillis":1700000000000,"appPackage":"io.github.lionelsy.zoteroreader","zotero":{"apiKey":null,"userId":null,"username":null,"readOnlyVerified":false},"oneDrive":{"clientId":null,"basePath":"Zotero/storage","refreshToken":null,"accountEmail":null,"accountDisplayName":null},"preferences":{"cacheLimitBytes":536870912,"showAutoTags":true,"pdfNightInvert":false,"pdfPaperTint":"SOFT_GRAY","pdfKeepScreenOn":true,"pdfSmartFitEnabled":false}}"""

    @Test
    fun everyLegacyPaperTintNameRestoresFromVersionOneAndTwoJson() {
        listOf(
            "ORIGINAL_WHITE" to PdfPaperTint.ORIGINAL_WHITE,
            "WARM_PAPER" to PdfPaperTint.WARM_PAPER,
            "SOFT_GRAY" to PdfPaperTint.SOFT_GRAY,
            "NIGHT" to PdfPaperTint.NIGHT
        ).forEach { (name, expected) ->
            val conflictingNightInvert = !expected.isNight
            val versionOne = decodeAndApply(versionOneTintBackup(name, conflictingNightInvert))
            assertEquals("version 1 $name tint", expected, versionOne.prefs.pdfPaperTint)
            assertEquals(
                "version 1 $name legacy flag",
                expected.isNight,
                versionOne.prefs.pdfNightInvert
            )
            assertEquals(
                "version 1 $name literal tint key",
                name,
                versionOne.generalStore.getString("pdf_paper_tint")
            )
            assertEquals(
                "version 1 $name literal legacy flag",
                expected.isNight,
                versionOne.generalStore.getBoolean("pdf_night_invert", !expected.isNight)
            )
            assertFalse("version 1 carries no keep-screen-on", versionOne.prefs.pdfKeepScreenOn)
            assertTrue("version 1 carries no smart-fit value", versionOne.prefs.pdfSmartFitEnabled)
            assertTrue(versionOne.report.restoredPreferences)

            val versionTwo = decodeAndApply(versionTwoTintBackup(name, conflictingNightInvert))
            assertEquals("version 2 $name tint", expected, versionTwo.prefs.pdfPaperTint)
            assertEquals(
                "version 2 $name legacy flag",
                expected.isNight,
                versionTwo.prefs.pdfNightInvert
            )
            assertEquals(
                "version 2 $name literal tint key",
                name,
                versionTwo.generalStore.getString("pdf_paper_tint")
            )
            assertEquals(
                "version 2 $name literal legacy flag",
                expected.isNight,
                versionTwo.generalStore.getBoolean("pdf_night_invert", !expected.isNight)
            )
            assertTrue("version 2 restores keep-screen-on", versionTwo.prefs.pdfKeepScreenOn)
            assertFalse("version 2 restores smart-fit", versionTwo.prefs.pdfSmartFitEnabled)
            assertEquals(268_435_456L, versionTwo.prefs.cacheLimitBytes)
            assertTrue(versionTwo.report.restoredPreferences)
        }
    }

    @Test
    fun legacyNightInvertOnlyBackupMigratesToNightOrThemeDefault() {
        val nightOnly = decodeAndApply(legacyNightInvertOnlyBackup(true))
        assertEquals(PdfPaperTint.NIGHT, nightOnly.prefs.pdfPaperTint)
        assertTrue(nightOnly.prefs.pdfNightInvert)
        assertEquals("NIGHT", nightOnly.generalStore.getString("pdf_paper_tint"))
        assertEquals(true, nightOnly.generalStore.getBoolean("pdf_night_invert", false))
        assertTrue(nightOnly.report.restoredPreferences)

        val nightOff = decodeAndApply(legacyNightInvertOnlyBackup(false))
        assertNull(nightOff.prefs.pdfPaperTint)
        assertFalse(nightOff.prefs.pdfNightInvert)
        assertNull(nightOff.generalStore.getString("pdf_paper_tint"))
        assertEquals(false, nightOff.generalStore.getBoolean("pdf_night_invert", true))

        val seededStore = InMemoryGeneralPrefsStore()
        seededStore.putString("pdf_last_light_paper_tint", "SOFT_GRAY")
        val remembered = decodeAndApply(legacyNightInvertOnlyBackup(false), seededStore)
        assertEquals(PdfPaperTint.SOFT_GRAY, remembered.prefs.pdfPaperTint)
        assertFalse(remembered.prefs.pdfNightInvert)
        assertEquals("SOFT_GRAY", seededStore.getString("pdf_paper_tint"))
        assertEquals("SOFT_GRAY", seededStore.getString("pdf_last_light_paper_tint"))
    }

    @Test
    fun unknownBackupPaperTintFallsBackToLegacyNightInvertBranch() {
        val sepiaWithNightOn = decodeAndApply(
            backupJson(
                1,
                """
                "pdfNightInvert": true,
                "pdfPaperTint": "SEPIA"
                """.trimIndent()
            )
        )
        assertEquals(PdfPaperTint.NIGHT, sepiaWithNightOn.prefs.pdfPaperTint)
        assertTrue(sepiaWithNightOn.prefs.pdfNightInvert)
        assertTrue(sepiaWithNightOn.report.restoredPreferences)

        val sepiaWithNightOff = decodeAndApply(
            backupJson(
                1,
                """
                "pdfNightInvert": false,
                "pdfPaperTint": "SEPIA"
                """.trimIndent()
            )
        )
        assertNull(sepiaWithNightOff.prefs.pdfPaperTint)
        assertFalse(sepiaWithNightOff.prefs.pdfNightInvert)
        assertNull(sepiaWithNightOff.generalStore.getString("pdf_paper_tint"))

        val preloadedStore = InMemoryGeneralPrefsStore()
        preloadedStore.putString("pdf_paper_tint", "SOFT_GRAY")
        preloadedStore.putBoolean("pdf_night_invert", false)
        val sepiaWithoutLegacyFlag = decodeAndApply(
            backupJson(
                1,
                """
                "pdfPaperTint": "SEPIA"
                """.trimIndent()
            ),
            preloadedStore
        )
        assertEquals(PdfPaperTint.SOFT_GRAY, sepiaWithoutLegacyFlag.prefs.pdfPaperTint)
        assertFalse(sepiaWithoutLegacyFlag.prefs.pdfNightInvert)
        assertEquals("SOFT_GRAY", preloadedStore.getString("pdf_paper_tint"))
        assertFalse(preloadedStore.getBoolean("pdf_night_invert", true))
        assertTrue(sepiaWithoutLegacyFlag.report.restoredPreferences)

        val nullTintWithNightOn = decodeAndApply(
            backupJson(
                1,
                """
                "pdfNightInvert": true,
                "pdfPaperTint": null
                """.trimIndent()
            )
        )
        assertEquals(PdfPaperTint.NIGHT, nullTintWithNightOn.prefs.pdfPaperTint)
        assertTrue(nullTintWithNightOn.prefs.pdfNightInvert)
        assertTrue(nullTintWithNightOn.report.restoredPreferences)
    }

    @Test
    fun missingBackupPreferenceFieldsDoNotOverwriteLocalComfortChoices() {
        val store = InMemoryGeneralPrefsStore()
        store.putString("pdf_paper_tint", "SOFT_GRAY")
        store.putString("pdf_last_light_paper_tint", "SOFT_GRAY")
        store.putBoolean("pdf_night_invert", false)
        store.putBoolean("pdf_keep_screen_on", true)
        store.putBoolean("pdf_smart_fit_enabled", false)

        val applied = decodeAndApply(cacheLimitOnlyBackup(1_048_576L), store)
        assertTrue(applied.report.restoredPreferences)
        assertEquals(PdfPaperTint.SOFT_GRAY, applied.prefs.pdfPaperTint)
        assertFalse(applied.prefs.pdfNightInvert)
        assertTrue(applied.prefs.pdfKeepScreenOn)
        assertFalse(applied.prefs.pdfSmartFitEnabled)
        // The production setter clamps a cache limit below 100 MB up to the minimum
        // 100 * 1024 * 1024, so the 1 MB backup value lands on that exact floor.
        assertEquals(104_857_600L, applied.prefs.cacheLimitBytes)
        assertEquals(104_857_600L, store.getLong("cache_limit_bytes", 0L))
        assertEquals("SOFT_GRAY", store.getString("pdf_paper_tint"))
        assertEquals("SOFT_GRAY", store.getString("pdf_last_light_paper_tint"))
        assertEquals(false, store.getBoolean("pdf_night_invert", true))
        assertEquals(true, store.getBoolean("pdf_keep_screen_on", false))
        assertEquals(false, store.getBoolean("pdf_smart_fit_enabled", true))
    }

    @Test
    fun capturedExportPlaintextMatchesFrozenJsonFixture() {
        val prefs = AppPreferences.createForTesting(strings = strings)
        prefs.cacheLimitBytes = 512L * 1024L * 1024L
        prefs.showAutoTags = true
        prefs.pdfPaperTint = PdfPaperTint.SOFT_GRAY
        prefs.pdfKeepScreenOn = true
        prefs.pdfSmartFitEnabled = false

        val payload = ConfigBackupManager.capture(prefs, nowMillis = 1700000000000L)
        val json = plaintextOf(payload)
        assertEquals(frozenExportJson, json)
        assertFalse("a default export carries no progress section", json.contains("\"progress\""))
        assertFalse(
            "the removed protection field is never exported",
            json.contains("screenProtectionEnabled")
        )
        assertFalse("the backup format has no minVersion field", json.contains("minVersion"))

        val encrypted = ConfigBackupManager.encode(payload, passphrase, strings)
        assertEquals(payload, ConfigBackupManager.decode(encrypted, passphrase, strings))

        val targetStore = InMemoryGeneralPrefsStore()
        val targetPrefs = AppPreferences.createForTesting(
            secretStore = PersistentFakeSecretStore(strings),
            generalStore = targetStore,
            strings = strings
        )
        val report = ConfigBackupManager.apply(targetPrefs, payload, strings)
        assertTrue(CredentialResilienceBridge.allCredentialWritesPersisted(targetPrefs))
        assertTrue(report.restoredPreferences)
        assertEquals(512L * 1024L * 1024L, targetPrefs.cacheLimitBytes)
        assertTrue(targetPrefs.showAutoTags)
        assertEquals(PdfPaperTint.SOFT_GRAY, targetPrefs.pdfPaperTint)
        assertFalse(targetPrefs.pdfNightInvert)
        assertTrue(targetPrefs.pdfKeepScreenOn)
        assertFalse(targetPrefs.pdfSmartFitEnabled)
        assertEquals("SOFT_GRAY", targetStore.getString("pdf_paper_tint"))
        assertEquals(false, targetStore.getBoolean("pdf_night_invert", true))
        assertEquals("SOFT_GRAY", targetStore.getString("pdf_last_light_paper_tint"))

        val defaultPayload = ConfigBackupManager.capture(
            AppPreferences.createForTesting(strings = strings),
            nowMillis = 0L
        )
        val defaultJson = plaintextOf(defaultPayload)
        assertTrue(defaultJson.contains("\"schemaVersion\":2"))
        assertTrue(defaultJson.contains("\"pdfPaperTint\":null"))
        assertTrue(defaultJson.contains("\"pdfNightInvert\":null"))
        assertTrue(defaultJson.contains("\"pdfKeepScreenOn\":false"))
        assertTrue(defaultJson.contains("\"pdfSmartFitEnabled\":true"))
        assertFalse(defaultJson.contains("\"progress\""))
    }

    @Test
    fun backupApplyWritesExactLiteralTintAndLegacyFlagKeys() {
        listOf(
            "ORIGINAL_WHITE" to PdfPaperTint.ORIGINAL_WHITE,
            "WARM_PAPER" to PdfPaperTint.WARM_PAPER,
            "SOFT_GRAY" to PdfPaperTint.SOFT_GRAY,
            "NIGHT" to PdfPaperTint.NIGHT
        ).forEach { (name, expected) ->
            val base = InMemoryGeneralPrefsStore()
            base.putString("pdf_last_light_paper_tint", "SOFT_GRAY")
            base.putString("pdf_paper_tint", "WARM_PAPER")
            base.putBoolean("pdf_night_invert", false)
            val store = RecordingGeneralPrefsStore(base)

            val applied = decodeAndApply(storedTintBackup(name), store)
            assertTrue(applied.report.restoredPreferences)
            assertEquals(expected, applied.prefs.pdfPaperTint)
            assertEquals(expected.isNight, applied.prefs.pdfNightInvert)
            assertEquals(name, store.getString("pdf_paper_tint"))
            assertEquals(expected.isNight, store.getBoolean("pdf_night_invert", !expected.isNight))
            assertTrue(
                "the stored tint must be written under the literal key",
                store.stringWrites.any { it == ("pdf_paper_tint" to name) }
            )
            assertTrue(
                "the legacy flag must be written under the literal key",
                store.booleanWrites.any { it == ("pdf_night_invert" to expected.isNight) }
            )
            if (expected.isNight) {
                assertEquals(
                    "night must not overwrite the remembered light paper",
                    "SOFT_GRAY",
                    store.getString("pdf_last_light_paper_tint")
                )
                assertTrue(
                    "night must not write the remembered light paper key",
                    store.stringWrites.none { it.first == "pdf_last_light_paper_tint" }
                )
            } else {
                assertEquals(name, store.getString("pdf_last_light_paper_tint"))
                assertTrue(
                    "a light tint must be remembered under the literal key",
                    store.stringWrites.any { it == ("pdf_last_light_paper_tint" to name) }
                )
            }
        }
    }
}
