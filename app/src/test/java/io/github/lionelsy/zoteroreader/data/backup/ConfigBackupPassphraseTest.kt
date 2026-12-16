package io.github.lionelsy.zoteroreader.data.backup

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.Json

class ConfigBackupPassphraseTest {

    private val strings = ResourceFileAppStrings()

    @Test
    fun newExportUsesSixHundredThousandIterationsAndAcceptsTwelveCharacterPassphrase() {
        val encrypted = ConfigBackupManager.encode(
            validSamplePayload(),
            "twelve charz".toCharArray(),
            strings
        )

        assertEquals(
            "ZOTEROOD-BACKUP",
            String(encrypted, 0, 15, Charsets.US_ASCII)
        )
        assertEquals(1, encrypted[15].toInt())
        assertEquals(600_000, ByteBuffer.wrap(encrypted).getInt(16))
    }

    @Test
    fun newExportRejectsPassphrasesShorterThanTwelveCharacters() {
        val expectedMessage = strings.format(R.string.settings_backup_passphrase_too_short, 12)
        for (short in listOf("eleven char", "12345678")) {
            val failure = assertThrows(ConfigBackupException::class.java) {
                ConfigBackupManager.encode(validSamplePayload(), short.toCharArray(), strings)
            }
            assertEquals(expectedMessage, failure.message)
        }
    }

    @Test
    fun newExportRejectsAllSpacesAndRepeatedCharacterPassphrases() {
        for (weak in listOf(" ".repeat(12), "aaaaaaaaaaaa")) {
            assertThrows(ConfigBackupException::class.java) {
                ConfigBackupManager.encode(validSamplePayload(), weak.toCharArray(), strings)
            }
        }
    }

    @Test
    fun legacyBackupsWithEightCharacterPassphrasesStillImportAcrossIterationRange() {
        val passphrase = "1234abcd".toCharArray()
        for (iterations in listOf(10_000, 210_000, 1_000_000)) {
            val legacy = legacyContainer(validSamplePayload(), passphrase, iterations)

            val decoded = ConfigBackupManager.decode(legacy, passphrase, strings)

            assertEquals("zotero-secret", decoded.zotero?.apiKey)
        }
    }

    @Test
    fun legacyBackupsWithDegenerateEightCharacterPassphrasesStillImport() {
        for (passphrase in listOf(" ".repeat(8), "aaaaaaaa")) {
            val legacy = legacyContainer(validSamplePayload(), passphrase.toCharArray(), 10_000)

            val decoded = ConfigBackupManager.decode(legacy, passphrase.toCharArray(), strings)

            assertEquals("zotero-secret", decoded.zotero?.apiKey)
        }
    }

    @Test
    fun legacyBackupHeaderRejectsIterationsOutsideSupportedRange() {
        val expectedMessage = strings[R.string.settings_backup_header_invalid]
        for (iterations in listOf(9_999, 1_000_001)) {
            val legacy = legacyContainer(
                validSamplePayload(),
                "1234abcd".toCharArray(),
                iterations
            )

            val failure = assertThrows(ConfigBackupException::class.java) {
                ConfigBackupManager.decode(legacy, "1234abcd".toCharArray(), strings)
            }
            assertEquals(expectedMessage, failure.message)
        }
    }

    private fun legacyContainer(
        payload: ConfigBackupPayload,
        passphrase: CharArray,
        iterations: Int
    ): ByteArray {
        val plaintext = Json { encodeDefaults = true }
            .encodeToString(ConfigBackupPayload.serializer(), payload)
            .toByteArray(Charsets.UTF_8)
        val salt = ByteArray(16) { (it + 1).toByte() }
        val iv = ByteArray(12) { (0x10 + it).toByte() }
        val spec = PBEKeySpec(passphrase, salt, iterations, 256)
        val key = try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(spec)
                .encoded
        } finally {
            spec.clearPassword()
        }
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.ENCRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(128, iv)
            )
            val ciphertext = cipher.doFinal(plaintext)
            ByteBuffer.allocate(15 + 1 + 4 + 16 + 12 + ciphertext.size).apply {
                put("ZOTEROOD-BACKUP".toByteArray(Charsets.US_ASCII))
                put(1.toByte())
                putInt(iterations)
                put(salt)
                put(iv)
                put(ciphertext)
            }.array()
        } finally {
            key.fill(0)
            plaintext.fill(0)
        }
    }

    private fun validSamplePayload() = ConfigBackupPayload(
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
