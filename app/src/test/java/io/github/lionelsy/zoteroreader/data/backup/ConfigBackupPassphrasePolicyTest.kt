package io.github.lionelsy.zoteroreader.data.backup

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

class ConfigBackupPassphrasePolicyTest {

    private val strings = ResourceFileAppStrings()

    @Test
    fun newExportAcceptsStrongPassphrasesAndRejectsShortWeakAndOversizedOnes() {
        val strong = "Abcdefghij1!"
        val encrypted = ConfigBackupManager.encode(
            validSamplePayload(),
            strong.toCharArray(),
            strings
        )
        val decoded = ConfigBackupManager.decode(encrypted, strong.toCharArray(), strings)
        assertEquals("zotero-secret", decoded.zotero?.apiKey)

        val tooShort = strings.format(R.string.settings_backup_passphrase_too_short, 12)
        for (short in listOf("1234567", "12345678", "12345678901")) {
            val failure = assertThrows(ConfigBackupException::class.java) {
                ConfigBackupManager.encode(validSamplePayload(), short.toCharArray(), strings)
            }
            assertEquals(tooShort, failure.message)
        }

        val tooWeak = strings[R.string.settings_backup_passphrase_too_weak]
        for (weak in listOf(" ".repeat(12), "a".repeat(12), "a".repeat(20), " ".repeat(16))) {
            val failure = assertThrows(ConfigBackupException::class.java) {
                ConfigBackupManager.encode(validSamplePayload(), weak.toCharArray(), strings)
            }
            assertEquals(tooWeak, failure.message)
        }

        val tooLong = assertThrows(ConfigBackupException::class.java) {
            ConfigBackupManager.encode(validSamplePayload(), "a".repeat(1025).toCharArray(), strings)
        }
        assertEquals(strings[R.string.settings_backup_passphrase_too_long], tooLong.message)

        // A fair passphrase is still a valid export: the strength hint never blocks saving.
        val fair = "abcdefghijkl"
        val fairDecoded = ConfigBackupManager.decode(
            ConfigBackupManager.encode(validSamplePayload(), fair.toCharArray(), strings),
            fair.toCharArray(),
            strings
        )
        assertEquals("zotero-secret", fairDecoded.zotero?.apiKey)
    }

    @Test
    fun strengthClassificationUsesLengthAndCharacterClasses() {
        assertEquals(BackupPassphraseStrength.WEAK, ConfigBackupPassphrasePolicy.strength("short"))
        assertEquals(BackupPassphraseStrength.WEAK, ConfigBackupPassphrasePolicy.strength("12345678901"))
        assertEquals(BackupPassphraseStrength.WEAK, ConfigBackupPassphrasePolicy.strength("Abcdefghijk"))
        assertEquals(
            BackupPassphraseStrength.WEAK,
            ConfigBackupPassphrasePolicy.strength(" ".repeat(12))
        )
        assertEquals(
            BackupPassphraseStrength.WEAK,
            ConfigBackupPassphrasePolicy.strength("aaaaaaaaaaaa")
        )
        assertEquals(
            BackupPassphraseStrength.WEAK,
            ConfigBackupPassphrasePolicy.strength("a".repeat(16))
        )

        assertEquals(
            BackupPassphraseStrength.FAIR,
            ConfigBackupPassphrasePolicy.strength("abcdefghijkl")
        )
        assertEquals(
            BackupPassphraseStrength.FAIR,
            ConfigBackupPassphrasePolicy.strength("abcdefghijkl1")
        )
        assertEquals(
            BackupPassphraseStrength.FAIR,
            ConfigBackupPassphrasePolicy.strength("abcdefghijkl12")
        )
        assertEquals(
            BackupPassphraseStrength.FAIR,
            ConfigBackupPassphrasePolicy.strength("abcdefghijklmnop")
        )

        assertEquals(
            BackupPassphraseStrength.STRONG,
            ConfigBackupPassphrasePolicy.strength("Abcdefghij1!")
        )
        assertEquals(
            BackupPassphraseStrength.STRONG,
            ConfigBackupPassphrasePolicy.strength("abcdefghijklmno1")
        )
        assertEquals(
            BackupPassphraseStrength.STRONG,
            ConfigBackupPassphrasePolicy.strength("correct horse battery staple")
        )
    }

    @Test
    fun degenerateCheckCoversBlankRepeatedAndOrdinaryPassphrases() {
        val degenerate = listOf("", " ", " \t\n ", "a", "aaaaaaaaaaaa", "xxxxxxxx")
        for (value in degenerate) {
            assertTrue("CharSequence: $value", ConfigBackupPassphrasePolicy.isDegenerate(value))
            assertTrue(
                "CharArray: $value",
                ConfigBackupPassphrasePolicy.isDegenerate(value.toCharArray())
            )
        }
        val ordinary = listOf("ab", "abcdefghijkl", "Abcdefghij1!", "correct horse battery staple")
        for (value in ordinary) {
            assertFalse("CharSequence: $value", ConfigBackupPassphrasePolicy.isDegenerate(value))
            assertFalse(
                "CharArray: $value",
                ConfigBackupPassphrasePolicy.isDegenerate(value.toCharArray())
            )
        }
    }

    @Test
    fun importAcceptsLegacyEightCharacterPassphrasesButRejectsSeven() {
        val seven = "1234567"
        val failure = assertThrows(ConfigBackupException::class.java) {
            ConfigBackupManager.decode(
                legacyContainer(validSamplePayload(), seven.toCharArray(), 10_000),
                seven.toCharArray(),
                strings
            )
        }
        assertEquals(
            strings.format(R.string.settings_backup_passphrase_too_short, 8),
            failure.message
        )

        val eight = "12345678"
        val decoded = ConfigBackupManager.decode(
            legacyContainer(validSamplePayload(), eight.toCharArray(), 10_000),
            eight.toCharArray(),
            strings
        )
        assertEquals("zotero-secret", decoded.zotero?.apiKey)
        assertEquals(123_456_789L, decoded.preferences?.cacheLimitBytes)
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
