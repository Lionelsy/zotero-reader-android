package io.github.lionelsy.zoteroreader.data.backup

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.ReadingProgressAttachmentRow
import io.github.lionelsy.zoteroreader.data.db.ReadingProgressItemRow
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.CredentialResilienceBridge
import io.github.lionelsy.zoteroreader.data.prefs.GeneralPrefsStore
import io.github.lionelsy.zoteroreader.data.prefs.InMemoryGeneralPrefsStore
import io.github.lionelsy.zoteroreader.data.prefs.InMemorySecretStore
import io.github.lionelsy.zoteroreader.data.prefs.OneDriveScopeStatus
import io.github.lionelsy.zoteroreader.data.prefs.PersistentFakeSecretStore
import io.github.lionelsy.zoteroreader.data.prefs.SecretStore
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.reading.PdfReadingComfort
import io.github.lionelsy.zoteroreader.domain.reading.PdfPaperTint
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
        val prefs = AppPreferences.createForTesting(
            secretStore = PersistentFakeSecretStore(strings),
            strings = ResourceFileAppStrings()
        )
        prefs.oneDriveAccessToken = "old-access"
        prefs.oneDriveRefreshToken = "old-refresh"
        prefs.oneDriveTokenExpiresAt = 999L

        val report = ConfigBackupManager.apply(prefs, samplePayload(), strings)
        assertTrue(
            "every credential write of the import must be persisted",
            CredentialResilienceBridge.allCredentialWritesPersisted(prefs)
        )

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
    }

    @Test
    fun apply_neverLeavesTheNewKeyPairedWithThePreviousAccountsUserId() {
        var recorder: AccountSnapshotRecorder? = null
        val prefs = AppPreferences.createForTesting(
            secretStore = RecordingSecretStore(strings, onWrite = { recorder?.onSecretWrite() }),
            generalStore = RecordingGeneralPrefsStore(
                beforeWrite = { recorder?.beforeGeneralWrite() },
                afterWrite = { recorder?.afterGeneralWrite() }
            ),
            strings = strings
        )
        prefs.zoteroApiKey = "KEY_ALICE"
        prefs.zoteroUserId = "111"
        prefs.zoteroUsername = "alice"
        prefs.zoteroReadOnlyVerified = false
        val activeRecorder = AccountSnapshotRecorder(prefs).also { it.start() }
        recorder = activeRecorder

        val report = ConfigBackupManager.apply(
            prefs,
            zoteroBackup(apiKey = "KEY_BOB", userId = "222", username = "bob"),
            strings
        )
        activeRecorder.finish()

        assertTrue(report.restoredZotero)
        assertTrue(
            "the apply step must have written at least one field",
            activeRecorder.snapshots.isNotEmpty()
        )
        val pairedWithOldUser = activeRecorder.snapshots.filter {
            it.apiKey == "KEY_BOB" && it.userId == "111"
        }
        assertTrue(
            "the new API Key was durable while the previous account's userId was still configured: " +
                pairedWithOldUser,
            pairedWithOldUser.isEmpty()
        )
        val incompleteIdentity = activeRecorder.snapshots.filter {
            it.apiKey == "KEY_BOB" && it.userId != null && !it.isCompleteNewAccount()
        }
        assertTrue(
            "the new API Key appeared without either no userId or the complete new account: " +
                incompleteIdentity,
            incompleteIdentity.isEmpty()
        )
        assertEquals("KEY_BOB", prefs.zoteroApiKey)
        assertEquals("222", prefs.zoteroUserId)
        assertEquals("bob", prefs.zoteroUsername)
        assertTrue(prefs.zoteroReadOnlyVerified)
    }

    @Test
    fun apply_whenWritingTheNewUserIdFails_leavesNoPairingWithTheOldAccount() {
        var recorder: AccountSnapshotRecorder? = null
        val prefs = AppPreferences.createForTesting(
            secretStore = RecordingSecretStore(strings, onWrite = { recorder?.onSecretWrite() }),
            generalStore = RecordingGeneralPrefsStore(
                failOnPutStringValue = "222",
                beforeWrite = { recorder?.beforeGeneralWrite() },
                afterWrite = { recorder?.afterGeneralWrite() }
            ),
            strings = strings
        )
        prefs.zoteroApiKey = "KEY_ALICE"
        prefs.zoteroUserId = "111"
        prefs.zoteroUsername = "alice"
        prefs.zoteroReadOnlyVerified = false
        val activeRecorder = AccountSnapshotRecorder(prefs).also { it.start() }
        recorder = activeRecorder

        assertThrows(IllegalStateException::class.java) {
            ConfigBackupManager.apply(
                prefs,
                zoteroBackup(apiKey = "KEY_BOB", userId = "222", username = "bob"),
                strings
            )
        }
        activeRecorder.finish()

        assertTrue(
            "the recorder must have sampled the account fields while the import ran",
            activeRecorder.snapshots.isNotEmpty()
        )
        val pairedWithOldUser = activeRecorder.snapshots.filter {
            it.apiKey == "KEY_BOB" && it.userId == "111"
        }
        assertTrue(
            "the new API Key appeared while the previous account's userId was still configured: " +
                pairedWithOldUser,
            pairedWithOldUser.isEmpty()
        )
        val incompleteIdentity = activeRecorder.snapshots.filter {
            it.apiKey == "KEY_BOB" && it.userId != null && !it.isCompleteNewAccount()
        }
        assertTrue(
            "the new API Key appeared without either no userId or the complete new account: " +
                incompleteIdentity,
            incompleteIdentity.isEmpty()
        )
        assertEquals("KEY_ALICE", prefs.zoteroApiKey)
        assertEquals("111", prefs.zoteroUserId)
        assertEquals("alice", prefs.zoteroUsername)
        assertFalse(
            "the previous account's readOnlyVerified flag must be restored",
            prefs.zoteroReadOnlyVerified
        )
        assertTrue(
            "every credential write, including the rollback restore, must be persisted",
            CredentialResilienceBridge.allCredentialWritesPersisted(prefs)
        )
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
    fun decode_rejectsABackupWithoutASchemaVersion() {
        assertDecodeRejected(
            """{"appPackage":"${ConfigBackupManager.APP_PACKAGE}"}""",
            "备份缺少版本号，不能导入"
        )
    }

    @Test
    fun decode_rejectsABackupWithANullSchemaVersion() {
        assertDecodeRejected(
            """{"schemaVersion":null,"appPackage":"${ConfigBackupManager.APP_PACKAGE}"}""",
            "备份缺少版本号，不能导入"
        )
    }

    @Test
    fun decode_rejectsABackupWithoutAnAppPackage() {
        assertDecodeRejected(
            """{"schemaVersion":2}""",
            "备份缺少应用包名，不能导入"
        )
    }

    @Test
    fun decode_rejectsABackupWithANullAppPackage() {
        assertDecodeRejected(
            """{"schemaVersion":2,"appPackage":null}""",
            "备份缺少应用包名，不能导入"
        )
    }

    @Test
    fun decode_rejectsABackupWithABlankAppPackage() {
        assertDecodeRejected(
            """{"schemaVersion":2,"appPackage":"   "}""",
            "备份缺少应用包名，不能导入"
        )
    }

    @Test
    fun encode_rejectsABackupWithABlankAppPackage() {
        val failure = assertThrows(ConfigBackupException::class.java) {
            ConfigBackupManager.encode(
                samplePayload().copy(appPackage = " "),
                passphrase,
                strings
            )
        }
        assertEquals("备份缺少应用包名，不能导入", failure.message)
    }

    @Test
    fun apply_rejectsABackupWithABlankAppPackage() {
        val prefs = AppPreferences.createForTesting(strings = strings)
        val failure = assertThrows(ConfigBackupException::class.java) {
            ConfigBackupManager.apply(
                prefs,
                samplePayload().copy(appPackage = " "),
                strings
            )
        }
        assertEquals("备份缺少应用包名，不能导入", failure.message)
    }

    @Test
    fun planImport_rejectsABackupWithABlankAppPackage() {
        val failure = assertThrows(ConfigBackupException::class.java) {
            ConfigBackupManager.planImport(
                currentUserId = "12345",
                currentUsername = "test-user",
                payload = samplePayload().copy(appPackage = " "),
                strings = strings
            )
        }
        assertEquals("备份缺少应用包名，不能导入", failure.message)
    }

    @Test
    fun apply_signedOutBackupDoesNotChangeALiveOneDriveSession() {
        val prefs = AppPreferences.createForTesting(
            secretStore = PersistentFakeSecretStore(strings),
            strings = ResourceFileAppStrings()
        )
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
        assertTrue(
            "every credential write of the import must be persisted",
            CredentialResilienceBridge.allCredentialWritesPersisted(prefs)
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

    @Test
    fun versionOneBackup_decodesPlansAndAppliesAsBefore() {
        // Exactly what a version 1 export wrote: schemaVersion 1 and no progress key at all.
        val versionOneJson = """
            {
              "schemaVersion": 1,
              "exportedAtEpochMillis": 1700000000000,
              "appPackage": "io.github.lionelsy.zoteroreader",
              "zotero": {
                "apiKey": "zotero-secret",
                "userId": "12345",
                "username": "test-user",
                "readOnlyVerified": true
              },
              "oneDrive": {
                "clientId": "00000000-0000-0000-0000-000000000001",
                "basePath": "Zotero/storage",
                "refreshToken": "refresh-secret",
                "accountEmail": "user@example.com",
                "accountDisplayName": "Test User"
              },
              "preferences": {
                "cacheLimitBytes": 123456789,
                "showAutoTags": true,
                "pdfNightInvert": true,
                "screenProtectionEnabled": true
              }
            }
        """.trimIndent()
        val encrypted = ConfigBackupCrypto.encrypt(
            versionOneJson.toByteArray(Charsets.UTF_8),
            passphrase,
            strings
        )

        val decoded = ConfigBackupManager.decode(encrypted, passphrase, strings)

        assertEquals(1, decoded.schemaVersion)
        assertNull("a version 1 backup has no progress section", decoded.progress)
        assertEquals(samplePayload().copy(schemaVersion = 1), decoded)

        val plan = ConfigBackupManager.planImport("12345", "test-user", decoded, strings)
        assertTrue(plan.restoresZotero)
        assertTrue(plan.restoresOneDrive)
        assertTrue(plan.restoresPreferences)
        assertFalse("the same account never asks to clear the library", plan.switchesZoteroAccount)
        assertNull(plan.accountSwitchConfirmation)

        val prefs = AppPreferences.createForTesting(
            secretStore = PersistentFakeSecretStore(strings),
            strings = strings
        )
        val report = ConfigBackupManager.apply(prefs, decoded, strings)
        assertTrue(
            "every credential write of the import must be persisted",
            CredentialResilienceBridge.allCredentialWritesPersisted(prefs)
        )
        assertTrue(report.restoredZotero)
        assertTrue(report.restoredOneDrive)
        assertTrue(report.restoredPreferences)
        assertEquals("zotero-secret", prefs.zoteroApiKey)
        assertEquals("refresh-secret", prefs.oneDriveRefreshToken)
        assertEquals(123_456_789L, prefs.cacheLimitBytes)
        assertTrue(prefs.showAutoTags)
    }

    @Test
    fun versionTwoPayloadWithProgress_roundTripsExactly() {
        val payload = samplePayload().copy(progress = sampleProgress())

        val decoded = ConfigBackupManager.decode(
            ConfigBackupManager.encode(payload, passphrase, strings),
            passphrase,
            strings
        )

        assertEquals(2, decoded.schemaVersion)
        assertEquals(payload, decoded)
        assertEquals(listOf("ITEM_A", "ITEM_B"), decoded.progress?.items?.map { it.k })
        assertEquals(listOf(true, false), decoded.progress?.items?.map { it.r })
        assertEquals(listOf("ATT_A", "ATT_B"), decoded.progress?.attachments?.map { it.k })
        assertEquals(listOf("COLL_A", "COLL_B"), decoded.progress?.collapsedCollectionKeys)
        assertEquals(listOf("COLL_C"), decoded.progress?.pinnedCollectionKeys)
    }

    @Test
    fun captureWritesProgressOnlyWhenItIsGiven() {
        val prefs = AppPreferences.createForTesting(strings = strings)

        assertNull(ConfigBackupManager.capture(prefs, nowMillis = 1L).progress)

        val without = plaintextOf(ConfigBackupManager.capture(prefs, nowMillis = 1L))
        assertFalse("an export without progress has no progress key", without.contains("\"progress\""))
        assertTrue(without.contains("\"schemaVersion\":2"))
        // Only the progress key is left out: every other null field keeps the shape a version 1
        // export wrote, so "the same information as before" is not just the decoded payload.
        assertTrue(without.contains("\"apiKey\":null"))
        assertTrue(without.contains("\"userId\":null"))
        assertTrue(without.contains("\"refreshToken\":null"))
        assertTrue(without.contains("\"accountEmail\":null"))

        val progress = sampleProgress()
        assertEquals(
            progress,
            ConfigBackupManager.capture(prefs, nowMillis = 1L, progress = progress).progress
        )
        val with = plaintextOf(
            ConfigBackupManager.capture(prefs, nowMillis = 1L, progress = progress)
        )
        assertTrue("the progress section is written when it is given", with.contains("\"progress\""))

        val decoded = ConfigBackupManager.decode(
            ConfigBackupManager.encode(
                ConfigBackupManager.capture(prefs, nowMillis = 1L, progress = progress),
                passphrase,
                strings
            ),
            passphrase,
            strings
        )
        assertEquals(progress, decoded.progress)
    }

    @Test
    fun progressWithNonPositiveValuesIsRejectedInsteadOfWrittenIntoTheLibrary() {
        val badItem = ReadingProgressConfigBackup(
            items = listOf(ReadingProgressItem(k = "ITEM_A", r = true, t = 0L))
        )
        val badAttachmentPage = ReadingProgressConfigBackup(
            attachments = listOf(ReadingProgressAttachment(k = "ATT_A", p = -1, n = 10))
        )
        val badTotalPages = ReadingProgressConfigBackup(
            attachments = listOf(ReadingProgressAttachment(k = "ATT_A", p = 3, n = -1))
        )

        for (progress in listOf(badItem, badAttachmentPage, badTotalPages)) {
            val failure = assertThrows(ConfigBackupException::class.java) {
                ConfigBackupManager.encode(
                    samplePayload().copy(progress = progress),
                    passphrase,
                    strings
                )
            }
            assertEquals(strings[R.string.settings_backup_progress_invalid], failure.message)
        }

        // Decoding validates as well, so a hand-built file cannot slip a value past the encoding
        // check and write a row the import would then treat as already having local progress.
        val json = """
            {
              "schemaVersion": 2,
              "appPackage": "${ConfigBackupManager.APP_PACKAGE}",
              "progress": { "items": [ { "k": "ITEM_A", "r": true, "t": -5 } ] }
            }
        """.trimIndent()
        val encrypted = ConfigBackupCrypto.encrypt(
            json.toByteArray(Charsets.UTF_8),
            passphrase,
            strings
        )
        val decodeFailure = assertThrows(ConfigBackupException::class.java) {
            ConfigBackupManager.decode(encrypted, passphrase, strings)
        }
        assertEquals(strings[R.string.settings_backup_progress_invalid], decodeFailure.message)
    }

    @Test
    fun theSameProgressRowsAlwaysProduceTheSameSection() {
        val items = listOf(
            ReadingProgressItemRow("ITEM_B", isRead = false, lastReadAt = 2_000L),
            ReadingProgressItemRow("ITEM_A", isRead = true, lastReadAt = 1_000L)
        )
        val attachments = listOf(
            ReadingProgressAttachmentRow("ATT_B", lastReadPage = 7, totalPages = 20),
            ReadingProgressAttachmentRow("ATT_A", lastReadPage = 3, totalPages = 12)
        )
        val collapsed = setOf("COLL_B", "COLL_A")
        val pinned = setOf("COLL_C")

        val first = ConfigBackupManager.readingProgress(items, attachments, collapsed, pinned)
        // Same data, different row order: a library that only reordered its rows must still
        // produce the same payload, so the encrypted file holds the same plaintext bytes.
        val second = ConfigBackupManager.readingProgress(
            items.reversed(),
            attachments.reversed(),
            collapsed.reversed().toSet(),
            pinned
        )

        assertEquals(first, second)
        assertEquals(listOf("ITEM_A", "ITEM_B"), first.items.map { it.k })
        assertEquals(listOf("ATT_A", "ATT_B"), first.attachments.map { it.k })
        assertEquals(listOf("COLL_A", "COLL_B"), first.collapsedCollectionKeys)
        assertEquals(listOf("COLL_C"), first.pinnedCollectionKeys)

        val prefs = AppPreferences.createForTesting(strings = strings)
        assertEquals(
            ConfigBackupManager.capture(prefs, nowMillis = 1L, progress = first),
            ConfigBackupManager.capture(prefs, nowMillis = 1L, progress = second)
        )
        // Same data must mean the same plaintext, byte for byte. Only the container's random salt
        // and IV make two encryptions of it differ.
        assertEquals(
            plaintextOf(ConfigBackupManager.capture(prefs, nowMillis = 1L, progress = first)),
            plaintextOf(ConfigBackupManager.capture(prefs, nowMillis = 1L, progress = second))
        )
    }

    @Test
    fun unsupportedSchemaVersionsAreRejected() {
        listOf(0, 3).forEach { version ->
            val message = strings.format(R.string.settings_backup_schema_unsupported, version)

            val encodeFailure = assertThrows(ConfigBackupException::class.java) {
                ConfigBackupManager.encode(
                    samplePayload().copy(schemaVersion = version),
                    passphrase,
                    strings
                )
            }
            assertEquals(message, encodeFailure.message)

            val json = """{"schemaVersion":$version,"appPackage":"${ConfigBackupManager.APP_PACKAGE}"}"""
            val encrypted = ConfigBackupCrypto.encrypt(
                json.toByteArray(Charsets.UTF_8),
                passphrase,
                strings
            )
            val decodeFailure = assertThrows(ConfigBackupException::class.java) {
                ConfigBackupManager.decode(encrypted, passphrase, strings)
            }
            assertEquals(message, decodeFailure.message)
        }
    }

    @Test
    fun aFullLibraryOfProgressStaysWellUnderTheSizeLimit() {
        val items = (1..1_600).map { index ->
            ReadingProgressItemRow(
                key = "ITEM%04d".format(index),
                isRead = index % 3 != 0,
                lastReadAt = 1_700_000_000_000L + index
            )
        }
        val attachments = (1..2_000).map { index ->
            ReadingProgressAttachmentRow(
                key = "ATT%05d".format(index),
                lastReadPage = (index % 499) + 1,
                totalPages = 500
            )
        }
        val payload = ConfigBackupManager.capture(
            AppPreferences.createForTesting(strings = strings),
            nowMillis = 1L,
            progress = ConfigBackupManager.readingProgress(
                items = items,
                attachments = attachments,
                collapsedCollectionKeys = (1..200).map { "COLL%03d".format(it) }.toSet(),
                pinnedCollectionKeys = (1..50).map { "COLL%03d".format(it) }.toSet()
            )
        )

        val encrypted = ConfigBackupManager.encode(payload, passphrase, strings)

        assertTrue(
            "1,600 items and 2,000 attachments must stay far below the 1 MB limit; " +
                "got ${encrypted.size} bytes",
            encrypted.size <= ConfigBackupManager.MAX_BACKUP_BYTES / 4
        )
    }

    @Test
    fun anOversizedBackupIsRejectedWithTheLimitCopy() {
        val items = (1..30_000).map { index ->
            ReadingProgressItemRow(
                key = "ITEM%06d".format(index),
                isRead = true,
                lastReadAt = 1_700_000_000_000L + index
            )
        }
        val payload = ConfigBackupManager.capture(
            AppPreferences.createForTesting(strings = strings),
            nowMillis = 1L,
            progress = ConfigBackupManager.readingProgress(items, emptyList(), emptySet(), emptySet())
        )

        val failure = assertThrows(ConfigBackupException::class.java) {
            ConfigBackupManager.encode(payload, passphrase, strings)
        }

        assertEquals(strings[R.string.settings_backup_export_too_large], failure.message)
    }

    @Test
    fun applyWritesOnlyTheConfiguration_andLeavesTheProgressToTheRestoreStep() {
        val withProgress = AppPreferences.createForTesting(
            secretStore = PersistentFakeSecretStore(strings),
            strings = strings
        )
        val withoutProgress = AppPreferences.createForTesting(
            secretStore = PersistentFakeSecretStore(strings),
            strings = strings
        )

        val with = ConfigBackupManager.apply(
            withProgress,
            samplePayload().copy(progress = sampleProgress()),
            strings
        )
        assertTrue(
            "every credential write of the import must be persisted",
            CredentialResilienceBridge.allCredentialWritesPersisted(withProgress)
        )
        val without = ConfigBackupManager.apply(withoutProgress, samplePayload(), strings)
        assertTrue(
            "every credential write of the import must be persisted",
            CredentialResilienceBridge.allCredentialWritesPersisted(withoutProgress)
        )

        // The progress section is written by the restore step after this one, against the account
        // that is configured then; applying a version 2 backup here is still only the
        // configuration restore, exactly like a version 1 backup.
        assertEquals(without, with)
        assertEquals(deviceConfiguration(withoutProgress), deviceConfiguration(withProgress))
    }

    @Test
    fun comfortPreferencesAreOptionalRoundTripAndKeepTheDocumentFormatVersion() {
        val prefs = AppPreferences.createForTesting(strings = strings)
        prefs.pdfPaperTint = PdfPaperTint.SOFT_GRAY
        prefs.pdfKeepScreenOn = true
        prefs.pdfSmartFitEnabled = false

        val captured = ConfigBackupManager.capture(prefs)
        assertEquals("SOFT_GRAY", captured.preferences?.pdfPaperTint)
        assertEquals(true, captured.preferences?.pdfKeepScreenOn)
        assertEquals(false, captured.preferences?.pdfSmartFitEnabled)
        assertEquals(false, captured.preferences?.pdfNightInvert)

        val decoded = ConfigBackupManager.decode(
            ConfigBackupManager.encode(captured, passphrase, strings),
            passphrase,
            strings
        )
        assertEquals(2, decoded.schemaVersion)
        assertEquals("SOFT_GRAY", decoded.preferences?.pdfPaperTint)
        assertEquals(true, decoded.preferences?.pdfKeepScreenOn)
        assertEquals(false, decoded.preferences?.pdfSmartFitEnabled)
        assertEquals(false, decoded.preferences?.pdfNightInvert)

        val untouched = AppPreferences.createForTesting(strings = strings)
        val untouchedCaptured = ConfigBackupManager.capture(untouched)
        assertNull("an unset tint stays null so the restore keeps resolving defaults", untouchedCaptured.preferences?.pdfPaperTint)
        assertNull(
            "an unchosen tint must not emit the legacy night flag's default",
            untouchedCaptured.preferences?.pdfNightInvert
        )
        assertEquals(false, untouchedCaptured.preferences?.pdfKeepScreenOn)
        assertEquals(true, untouchedCaptured.preferences?.pdfSmartFitEnabled)

        val defaults = PreferencesConfigBackup()
        assertNull(defaults.pdfPaperTint)
        assertNull(defaults.pdfKeepScreenOn)
        assertNull(defaults.pdfSmartFitEnabled)
    }

    @Test
    fun aBackupWithoutTheNewComfortFieldsLeavesTheDeviceComfortValuesUntouched() {
        val prefs = AppPreferences.createForTesting(
            secretStore = PersistentFakeSecretStore(strings),
            strings = strings
        )
        prefs.pdfPaperTint = PdfPaperTint.SOFT_GRAY
        prefs.pdfKeepScreenOn = true
        prefs.pdfSmartFitEnabled = false
        prefs.cacheLimitBytes = 512L * 1024 * 1024
        prefs.showAutoTags = false

        val payload = ConfigBackupPayload(
            schemaVersion = ConfigBackupManager.SCHEMA_VERSION,
            exportedAtEpochMillis = 1_700_000_000_000L,
            appPackage = ConfigBackupManager.APP_PACKAGE,
            preferences = PreferencesConfigBackup(
                cacheLimitBytes = 256L * 1024 * 1024,
                showAutoTags = true,
                pdfNightInvert = null
            )
        )

        val report = ConfigBackupManager.apply(prefs, payload, strings)
        assertTrue(
            "every credential write of the import must be persisted",
            CredentialResilienceBridge.allCredentialWritesPersisted(prefs)
        )

        assertTrue(report.restoredPreferences)
        assertTrue(report.restoredCacheLimit)
        assertEquals(PdfPaperTint.SOFT_GRAY, prefs.pdfPaperTint)
        assertTrue(prefs.pdfKeepScreenOn)
        assertFalse(prefs.pdfSmartFitEnabled)
        assertFalse(prefs.pdfNightInvert)
        // The legacy fields were applied, proving the apply step really ran.
        assertEquals(256L * 1024 * 1024, prefs.cacheLimitBytes)
        assertTrue(prefs.showAutoTags)
    }

    @Test
    fun aLegacyOnlyBackupMigratesTheLegacyNightInvertIntoThePaperTint() {
        val prefs = AppPreferences.createForTesting(
            secretStore = PersistentFakeSecretStore(strings),
            strings = strings
        )
        prefs.pdfPaperTint = PdfPaperTint.SOFT_GRAY
        prefs.pdfKeepScreenOn = true
        prefs.pdfSmartFitEnabled = false

        val legacyOn = ConfigBackupPayload(
            preferences = PreferencesConfigBackup(pdfNightInvert = true)
        )
        ConfigBackupManager.apply(prefs, legacyOn, strings)
        assertTrue(
            "every credential write of the import must be persisted",
            CredentialResilienceBridge.allCredentialWritesPersisted(prefs)
        )
        assertTrue(prefs.pdfNightInvert)
        assertEquals(PdfPaperTint.NIGHT, prefs.pdfPaperTint)
        assertTrue(prefs.pdfKeepScreenOn)
        assertFalse(prefs.pdfSmartFitEnabled)

        val legacyOff = ConfigBackupPayload(
            preferences = PreferencesConfigBackup(pdfNightInvert = false)
        )
        ConfigBackupManager.apply(prefs, legacyOff, strings)
        assertTrue(
            "every credential write of the import must be persisted",
            CredentialResilienceBridge.allCredentialWritesPersisted(prefs)
        )
        assertFalse(prefs.pdfNightInvert)
        assertEquals(PdfPaperTint.SOFT_GRAY, prefs.pdfPaperTint)
        assertTrue(prefs.pdfKeepScreenOn)
        assertFalse(prefs.pdfSmartFitEnabled)

        val fresh = AppPreferences.createForTesting(
            secretStore = PersistentFakeSecretStore(strings),
            strings = strings
        )
        ConfigBackupManager.apply(fresh, legacyOn, strings)
        assertTrue(
            "every credential write of the import must be persisted",
            CredentialResilienceBridge.allCredentialWritesPersisted(fresh)
        )
        assertTrue(fresh.pdfNightInvert)
        assertEquals(PdfPaperTint.NIGHT, fresh.pdfPaperTint)
        ConfigBackupManager.apply(fresh, legacyOff, strings)
        assertTrue(
            "every credential write of the import must be persisted",
            CredentialResilienceBridge.allCredentialWritesPersisted(fresh)
        )
        assertFalse(fresh.pdfNightInvert)
        assertNull(
            "night off without a remembered light paper keeps the theme default instead of storing warm paper",
            fresh.pdfPaperTint
        )
        assertEquals(
            PdfPaperTint.WARM_PAPER,
            PdfReadingComfort.resolvePaperTint(
                storedTint = fresh.pdfPaperTint,
                legacyNightInvert = fresh.pdfNightInvert,
                appDarkTheme = false
            )
        )
        assertEquals(
            PdfPaperTint.NIGHT,
            PdfReadingComfort.resolvePaperTint(
                storedTint = fresh.pdfPaperTint,
                legacyNightInvert = fresh.pdfNightInvert,
                appDarkTheme = true
            )
        )
    }

    @Test
    fun aNullTintLegacyNightOffBackupKeepsTheDarkThemeDefaultAcrossRestoreAndReExport() {
        val legacyOff = ConfigBackupPayload(
            preferences = PreferencesConfigBackup(pdfNightInvert = false)
        )
        val restored = AppPreferences.createForTesting(
            secretStore = PersistentFakeSecretStore(strings),
            strings = strings
        )
        ConfigBackupManager.apply(restored, legacyOff, strings)
        assertTrue(
            "every credential write of the import must be persisted",
            CredentialResilienceBridge.allCredentialWritesPersisted(restored)
        )

        assertNull("the unchosen tint must stay unset, not become warm paper", restored.pdfPaperTint)
        assertFalse(restored.pdfNightInvert)
        assertEquals(
            "a dark-theme device keeps its night default after the restore",
            PdfPaperTint.NIGHT,
            PdfReadingComfort.resolvePaperTint(
                storedTint = restored.pdfPaperTint,
                legacyNightInvert = restored.pdfNightInvert,
                appDarkTheme = true
            )
        )
        assertEquals(
            PdfPaperTint.WARM_PAPER,
            PdfReadingComfort.resolvePaperTint(
                storedTint = restored.pdfPaperTint,
                legacyNightInvert = restored.pdfNightInvert,
                appDarkTheme = false
            )
        )

        val reExported = ConfigBackupManager.capture(restored)
        assertNull("re-exporting must not solidify a default tint", reExported.preferences?.pdfPaperTint)
        assertNull("re-exporting must not solidify the legacy flag either", reExported.preferences?.pdfNightInvert)

        val captured = ConfigBackupManager.capture(
            AppPreferences.createForTesting(
                secretStore = PersistentFakeSecretStore(strings),
                strings = strings
            )
        )
        val roundTripped = AppPreferences.createForTesting(
            secretStore = PersistentFakeSecretStore(strings),
            strings = strings
        )
        ConfigBackupManager.apply(roundTripped, captured, strings)
        assertTrue(
            "every credential write of the import must be persisted",
            CredentialResilienceBridge.allCredentialWritesPersisted(roundTripped)
        )
        assertNull(roundTripped.pdfPaperTint)
        assertFalse(roundTripped.pdfNightInvert)
        assertEquals(
            PdfPaperTint.NIGHT,
            PdfReadingComfort.resolvePaperTint(
                storedTint = roundTripped.pdfPaperTint,
                legacyNightInvert = roundTripped.pdfNightInvert,
                appDarkTheme = true
            )
        )
    }

    @Test
    fun aBackupTintWinsOverAConflictingLegacyNightFlag() {
        val prefs = AppPreferences.createForTesting(
            secretStore = PersistentFakeSecretStore(strings),
            strings = strings
        )

        ConfigBackupManager.apply(
            prefs,
            ConfigBackupPayload(
                preferences = PreferencesConfigBackup(
                    pdfNightInvert = false,
                    pdfPaperTint = "NIGHT"
                )
            ),
            strings
        )
        assertTrue(
            "every credential write of the import must be persisted",
            CredentialResilienceBridge.allCredentialWritesPersisted(prefs)
        )
        assertTrue(prefs.pdfNightInvert)
        assertEquals(PdfPaperTint.NIGHT, prefs.pdfPaperTint)

        ConfigBackupManager.apply(
            prefs,
            ConfigBackupPayload(
                preferences = PreferencesConfigBackup(
                    pdfNightInvert = true,
                    pdfPaperTint = "WARM_PAPER"
                )
            ),
            strings
        )
        assertTrue(
            "every credential write of the import must be persisted",
            CredentialResilienceBridge.allCredentialWritesPersisted(prefs)
        )
        assertFalse(prefs.pdfNightInvert)
        assertEquals(PdfPaperTint.WARM_PAPER, prefs.pdfPaperTint)

        // An unknown tint name is ignored rather than clearing the device's choice.
        ConfigBackupManager.apply(
            prefs,
            ConfigBackupPayload(
                preferences = PreferencesConfigBackup(pdfPaperTint = "NOT_A_TINT")
            ),
            strings
        )
        assertTrue(
            "every credential write of the import must be persisted",
            CredentialResilienceBridge.allCredentialWritesPersisted(prefs)
        )
        assertEquals(PdfPaperTint.WARM_PAPER, prefs.pdfPaperTint)
    }

    private fun assertDecodeRejected(json: String, expectedMessage: String) {
        val encrypted = ConfigBackupCrypto.encrypt(
            json.toByteArray(Charsets.UTF_8),
            passphrase,
            strings
        )
        val failure = assertThrows(ConfigBackupException::class.java) {
            ConfigBackupManager.decode(encrypted, passphrase, strings)
        }
        assertEquals(expectedMessage, failure.message)
    }

    private fun plaintextOf(payload: ConfigBackupPayload): String =
        ConfigBackupCrypto.decrypt(
            ConfigBackupManager.encode(payload, passphrase, strings),
            passphrase,
            strings
        ).toString(Charsets.UTF_8)

    private fun sampleProgress() = ConfigBackupManager.readingProgress(
        items = listOf(
            ReadingProgressItemRow("ITEM_B", isRead = false, lastReadAt = 2_000L),
            ReadingProgressItemRow("ITEM_A", isRead = true, lastReadAt = 1_000L)
        ),
        attachments = listOf(
            ReadingProgressAttachmentRow("ATT_B", lastReadPage = 7, totalPages = 20),
            ReadingProgressAttachmentRow("ATT_A", lastReadPage = 3, totalPages = 12)
        ),
        collapsedCollectionKeys = setOf("COLL_B", "COLL_A"),
        pinnedCollectionKeys = setOf("COLL_C")
    )

    private fun deviceConfiguration(prefs: AppPreferences): List<Any?> = listOf(
        prefs.zoteroApiKey,
        prefs.zoteroUserId,
        prefs.zoteroUsername,
        prefs.zoteroReadOnlyVerified,
        prefs.oneDriveClientId,
        prefs.oneDriveBasePath,
        prefs.oneDriveRefreshToken,
        prefs.oneDriveAccountEmail,
        prefs.oneDriveAccountDisplayName,
        prefs.cacheLimitBytes,
        prefs.showAutoTags,
        prefs.pdfNightInvert
    )

    private fun zoteroBackup(
        apiKey: String,
        userId: String,
        username: String
    ) = samplePayload().copy(
        zotero = ZoteroConfigBackup(
            apiKey = apiKey,
            userId = userId,
            username = username,
            readOnlyVerified = true
        ),
        oneDrive = null,
        preferences = null
    )

    private data class AccountState(
        val apiKey: String?,
        val userId: String?,
        val username: String?,
        val readOnlyVerified: Boolean
    ) {
        fun isCompleteNewAccount(): Boolean =
            userId == "222" && username == "bob" && readOnlyVerified
    }

    /**
     * Samples the account fields after every write. Secret writes are wrapped by the resilient
     * store, so they are sampled at the next safe point: before the next general preference write,
     * which still sees the state right after the secret write and before that general write.
     */
    private class AccountSnapshotRecorder(private val prefs: AppPreferences) {
        val snapshots = mutableListOf<AccountState>()
        private var recording = false
        private var deferredSecretWrites = 0

        fun start() {
            snapshots.clear()
            deferredSecretWrites = 0
            recording = true
        }

        fun onSecretWrite() {
            if (recording) deferredSecretWrites++
        }

        fun beforeGeneralWrite() {
            if (!recording) return
            repeat(deferredSecretWrites) { snapshots += read() }
            deferredSecretWrites = 0
        }

        fun afterGeneralWrite() {
            if (recording) snapshots += read()
        }

        fun finish() {
            beforeGeneralWrite()
            recording = false
        }

        private fun read() = AccountState(
            apiKey = prefs.zoteroApiKey,
            userId = prefs.zoteroUserId,
            username = prefs.zoteroUsername,
            readOnlyVerified = prefs.zoteroReadOnlyVerified
        )
    }

    private class RecordingSecretStore(
        override val strings: AppStrings,
        private val onWrite: () -> Unit
    ) : SecretStore {
        private val base = InMemorySecretStore(strings)
        override val isHardwareBackedPersistent: Boolean = true

        override fun getString(key: String): String? = base.getString(key)

        override fun putString(key: String, value: String?) {
            base.putString(key, value)
            onWrite()
        }

        override fun getLong(key: String, defaultValue: Long): Long =
            base.getLong(key, defaultValue)

        override fun putLong(key: String, value: Long) = base.putLong(key, value)

        override fun removeKeys(vararg keys: String) {
            base.removeKeys(*keys)
            onWrite()
        }

        override fun clearAll() = base.clearAll()
    }

    private class RecordingGeneralPrefsStore(
        private val failOnPutStringValue: String? = null,
        private val beforeWrite: () -> Unit = {},
        private val afterWrite: () -> Unit = {}
    ) : GeneralPrefsStore {
        private val base = InMemoryGeneralPrefsStore()

        override fun getString(key: String): String? = base.getString(key)

        override fun putString(key: String, value: String?) {
            beforeWrite()
            if (failOnPutStringValue != null && value == failOnPutStringValue) {
                throw IllegalStateException("refusing to persist $value")
            }
            base.putString(key, value)
            afterWrite()
        }

        override fun getLong(key: String, defaultValue: Long): Long =
            base.getLong(key, defaultValue)

        override fun putLong(key: String, value: Long) = base.putLong(key, value)

        override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
            base.getBoolean(key, defaultValue)

        override fun putBoolean(key: String, value: Boolean) {
            beforeWrite()
            base.putBoolean(key, value)
            afterWrite()
        }

        override fun removeKeys(vararg keys: String) {
            beforeWrite()
            base.removeKeys(*keys)
            afterWrite()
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
            pdfNightInvert = true
        )
    )
}
