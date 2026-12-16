package io.github.lionelsy.zoteroreader.data.backup

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer

class ConfigBackupDocumentWriterTest {

    private val strings = ResourceFileAppStrings()
    private val english = EnglishTestStrings()

    @Test
    fun verifiedWriteSnapshotsWritesReadsBackAndSucceeds() {
        val io = FakeDocumentIo()
        val bytes = validContainer()

        ConfigBackupDocumentWriter(io, strings).write(bytes)

        assertEquals(listOf("snapshot", "write", "readBack"), io.events)
        assertEquals(1, io.writes.size)
        assertTrue(io.writes.single().contentEquals(bytes))
        assertTrue(io.stored!!.contentEquals(bytes))
        assertEquals(ConfigBackupManager.MAX_BACKUP_BYTES, io.snapshotMaxBytesSeen)
        assertEquals(ConfigBackupManager.MAX_BACKUP_BYTES, io.readBackMaxBytesSeen)
    }

    @Test
    fun encodedBackupRoundTripsThroughWriterAndDecode() {
        val payload = ConfigBackupManager.capture(
            AppPreferences.createForTesting(strings = strings),
            nowMillis = 1_700_000_000_000L
        )
        val passphrase = "correct horse battery staple".toCharArray()
        val encrypted = ConfigBackupManager.encode(payload, passphrase, strings)
        val io = FakeDocumentIo()

        ConfigBackupDocumentWriter(io, strings).write(encrypted)

        assertEquals(listOf("snapshot", "write", "readBack"), io.events)
        assertTrue(io.stored!!.contentEquals(encrypted))
        val decoded = ConfigBackupManager.decode(io.stored!!, passphrase, strings)
        assertEquals(ConfigBackupManager.APP_PACKAGE, decoded.appPackage)
        assertEquals(1_700_000_000_000L, decoded.exportedAtEpochMillis)
        assertEquals(payload.preferences, decoded.preferences)
    }

    @Test
    fun readBackMismatchRestoresExistingContentAndReportsRestored() {
        val old = "previous backup content".toByteArray()
        val io = FakeDocumentIo(old)
        io.readBackHandler = { call, current ->
            if (call == 0) {
                current.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 0x01).toByte() }
            } else {
                current
            }
        }

        val failure = assertWriteFails(
            strings.format(
                R.string.settings_backup_export_failed_restored,
                strings[R.string.settings_backup_export_verify_failed]
            )
        ) {
            ConfigBackupDocumentWriter(io, strings).write(validContainer())
        }

        assertEquals("old content must be restored byte for byte", old.toList(), io.stored!!.toList())
        assertEquals(listOf("snapshot", "write", "readBack", "write", "readBack"), io.events)
        assertEquals(2, io.writes.size)
        assertTrue(io.writes[1].contentEquals(old))
        assertTrue(failure.cause is ConfigBackupException)
    }

    @Test
    fun partialWriteFailureRestoresExistingContentByteForByte() {
        val old = ByteArray(40) { (it * 3 + 1).toByte() }
        val io = FakeDocumentIo(old)
        io.writeHandler = { call, bytes, _ ->
            if (call == 0) {
                io.stored = bytes.copyOf(bytes.size / 2)
                throw IOException("disk full")
            }
            bytes.copyOf()
        }

        val failure = assertWriteFails(
            strings.format(R.string.settings_backup_export_failed_restored, "disk full")
        ) {
            ConfigBackupDocumentWriter(io, strings).write(validContainer())
        }

        assertEquals("disk full", failure.cause?.message)
        assertTrue("the arbitrary previous bytes are restored without format checks", io.stored!!.contentEquals(old))
        assertEquals(listOf("snapshot", "write", "write", "readBack"), io.events)
        assertEquals(2, io.writes.size)
        assertTrue(io.writes[1].contentEquals(old))
    }

    @Test
    fun syncFailureAfterFullWriteRestoresExistingContent() {
        val old = "old sync target".toByteArray()
        val io = FakeDocumentIo(old)
        io.writeHandler = { call, bytes, _ ->
            if (call == 0) {
                io.stored = bytes.copyOf()
                throw IOException("sync failed")
            }
            bytes.copyOf()
        }

        val failure = assertWriteFails(
            strings.format(R.string.settings_backup_export_failed_restored, "sync failed")
        ) {
            ConfigBackupDocumentWriter(io, strings).write(validContainer())
        }

        assertEquals("sync failed", failure.cause?.message)
        assertTrue(io.stored!!.contentEquals(old))
        assertEquals(listOf("snapshot", "write", "write", "readBack"), io.events)
    }

    @Test
    fun truncatingProviderLeavingTrailingBytesIsRejectedAndRestored() {
        val old = "older and longer trailing bytes".toByteArray()
        val io = FakeDocumentIo(old)
        io.writeHandler = { call, bytes, current ->
            if (call == 0) {
                (current ?: ByteArray(0)) + bytes
            } else {
                bytes.copyOf()
            }
        }

        val failure = assertWriteFails(
            strings.format(
                R.string.settings_backup_export_failed_restored,
                strings[R.string.settings_backup_export_verify_failed]
            )
        ) {
            ConfigBackupDocumentWriter(io, strings).write(validContainer())
        }

        assertTrue("trailing old bytes must fail the length check", failure.message!!.contains("恢复"))
        assertTrue(io.stored!!.contentEquals(old))
        assertEquals(listOf("snapshot", "write", "readBack", "write", "readBack"), io.events)
    }

    @Test
    fun truncatedReadBackRestoresExistingContentAndReportsRestored() {
        val old = "previous backup".toByteArray()
        val io = FakeDocumentIo(old)
        io.readBackHandler = { call, current ->
            if (call == 0) current.copyOf(current.size - 1) else current
        }

        assertWriteFails(
            strings.format(
                R.string.settings_backup_export_failed_restored,
                strings[R.string.settings_backup_export_verify_failed]
            )
        ) {
            ConfigBackupDocumentWriter(io, strings).write(validContainer())
        }

        assertTrue(io.stored!!.contentEquals(old))
        assertEquals(listOf("snapshot", "write", "readBack", "write", "readBack"), io.events)
    }

    @Test
    fun readBackFailureIsTreatedAsVerificationFailureAndRestoresOldContent() {
        val old = "previous backup".toByteArray()
        val io = FakeDocumentIo(old)
        io.readBackHandler = { call, current ->
            if (call == 0) throw IOException("read failed") else current
        }

        val failure = assertWriteFails(
            strings.format(
                R.string.settings_backup_export_failed_restored,
                strings[R.string.settings_backup_export_verify_failed]
            )
        ) {
            ConfigBackupDocumentWriter(io, strings).write(validContainer())
        }

        assertEquals("read failed", failure.cause?.message)
        assertTrue(io.stored!!.contentEquals(old))
        assertEquals(listOf("snapshot", "write", "readBack", "write", "readBack"), io.events)
    }

    @Test
    fun invalidContainerHeaderAfterIdenticalReadBackIsRejectedAndRestored() {
        val old = "previous backup".toByteArray()
        val io = FakeDocumentIo(old)
        val badHeader = validContainer(version = 2)

        val failure = assertWriteFails(
            strings.format(
                R.string.settings_backup_export_failed_restored,
                strings[R.string.settings_backup_export_verify_failed]
            )
        ) {
            ConfigBackupDocumentWriter(io, strings).write(badHeader)
        }

        assertTrue("the header error must not leak as the user-facing wording", failure.message!!.contains("已恢复"))
        assertFalse(failure.message!!.contains("版本"))
        assertTrue(io.stored!!.contentEquals(old))
        assertEquals(listOf("snapshot", "write", "readBack", "write", "readBack"), io.events)
        assertTrue(io.writes[0].contentEquals(badHeader))
    }

    @Test
    fun restoreWriteFailureReportsPossibleDamageAndWarnsNotToDelete() {
        val old = "previous backup content".toByteArray()

        val io = FakeDocumentIo(old)
        io.writeHandler = { call, bytes, _ ->
            if (call == 0) {
                io.stored = bytes.copyOf(bytes.size / 2)
                throw IOException("disk full")
            }
            throw IOException("restore failed")
        }
        val failure = assertWriteFails(
            strings.format(R.string.settings_backup_export_failed_damaged, "disk full")
        ) {
            ConfigBackupDocumentWriter(io, strings).write(validContainer())
        }
        assertEquals("disk full", failure.cause?.message)
        assertTrue(failure.message!!.contains("请不要删除该文件"))
        assertFalse(failure.message!!.contains("已恢复为写入前的内容"))
        assertEquals(listOf("snapshot", "write", "write"), io.events)

        val englishIo = FakeDocumentIo(old)
        englishIo.writeHandler = { call, bytes, _ ->
            if (call == 0) {
                englishIo.stored = bytes.copyOf(bytes.size / 2)
                throw IOException("disk full")
            }
            throw IOException("restore failed")
        }
        val englishFailure = assertWriteFails(
            english.format(R.string.settings_backup_export_failed_damaged, "disk full")
        ) {
            ConfigBackupDocumentWriter(englishIo, english).write(validContainer())
        }
        assertTrue(englishFailure.message!!.contains("do not delete it"))
        assertFalse(englishFailure.message!!.contains("restored"))
    }

    @Test
    fun restoreReadBackMismatchReportsPossibleDamageAndWarnsNotToDelete() {
        val old = "previous backup content".toByteArray()
        val io = FakeDocumentIo(old)
        io.writeHandler = { call, bytes, _ ->
            if (call == 0) {
                io.stored = bytes.copyOf(bytes.size / 2)
                throw IOException("disk full")
            }
            bytes.copyOf()
        }
        io.readBackHandler = { _, current ->
            current.copyOf().also { it[0] = (it[0].toInt() xor 0xFF).toByte() }
        }

        val failure = assertWriteFails(
            strings.format(R.string.settings_backup_export_failed_damaged, "disk full")
        ) {
            ConfigBackupDocumentWriter(io, strings).write(validContainer())
        }

        assertEquals("disk full", failure.cause?.message)
        assertTrue(io.stored!!.contentEquals(old))
        assertEquals(listOf("snapshot", "write", "write", "readBack"), io.events)

        val englishIo = FakeDocumentIo(old)
        englishIo.writeHandler = { call, bytes, _ ->
            if (call == 0) {
                englishIo.stored = bytes.copyOf(bytes.size / 2)
                throw IOException("disk full")
            }
            bytes.copyOf()
        }
        englishIo.readBackHandler = { _, current ->
            current.copyOf().also { it[0] = (it[0].toInt() xor 0xFF).toByte() }
        }
        assertWriteFails(
            english.format(R.string.settings_backup_export_failed_damaged, "disk full")
        ) {
            ConfigBackupDocumentWriter(englishIo, english).write(validContainer())
        }
    }

    @Test
    fun newDocumentFailureReportsPlainExportFailureWithoutRestore() {
        val io = FakeDocumentIo()
        io.writeHandler = { _, bytes, _ ->
            io.stored = bytes.copyOf(bytes.size / 2)
            throw IOException("disk full")
        }

        val failure = assertWriteFails(
            strings.format(R.string.settings_backup_export_failed, "disk full")
        ) {
            ConfigBackupDocumentWriter(io, strings).write(validContainer())
        }

        assertEquals("disk full", failure.cause?.message)
        assertEquals(listOf("snapshot", "write"), io.events)
        assertEquals(1, io.writes.size)
        assertFalse(failure.message!!.contains("恢复"))
    }

    @Test
    fun emptyTargetVerificationFailureReportsPlainExportFailure() {
        val io = FakeDocumentIo()

        assertWriteFails(
            strings.format(
                R.string.settings_backup_export_failed,
                strings[R.string.settings_backup_export_verify_failed]
            )
        ) {
            ConfigBackupDocumentWriter(io, strings).write(validContainer(version = 2))
        }

        assertEquals(listOf("snapshot", "write", "readBack"), io.events)
        assertEquals(1, io.writes.size)
    }

    @Test
    fun failureWithoutMessageUsesLocalizedFallback() {
        val io = FakeDocumentIo()
        io.writeHandler = { _, _, _ -> throw IOException() }

        assertWriteFails(
            strings.format(
                R.string.settings_backup_export_failed,
                strings[R.string.settings_backup_write_failed_fallback]
            )
        ) {
            ConfigBackupDocumentWriter(io, strings).write(validContainer())
        }

        val untouched = FakeDocumentIo("old".toByteArray())
        untouched.writeHandler = { _, _, _ ->
            throw ConfigBackupTargetUntouchedException(IOException())
        }

        assertWriteFails(
            strings.format(
                R.string.settings_backup_export_failed,
                strings[R.string.settings_backup_write_failed_fallback]
            )
        ) {
            ConfigBackupDocumentWriter(untouched, strings).write(validContainer())
        }
        assertEquals(listOf("snapshot", "write"), untouched.events)
    }

    @Test
    fun existingTargetTooLargeIsRefusedWithoutWriting() {
        val old = ByteArray(17) { it.toByte() }
        val io = FakeDocumentIo(old)

        val failure = assertWriteFails(strings[R.string.settings_backup_export_target_too_large]) {
            ConfigBackupDocumentWriter(io, strings, maxBytes = 16).write(ByteArray(8))
        }

        assertTrue(failure.message!!.contains("1 MB"))
        assertEquals(listOf("snapshot"), io.events)
        assertTrue(io.writes.isEmpty())
        assertTrue(io.stored!!.contentEquals(old))
        assertEquals(16, io.snapshotMaxBytesSeen)
    }

    @Test
    fun oversizedBackupIsRefusedBeforeTouchingTarget() {
        val io = FakeDocumentIo("old".toByteArray())

        assertWriteFails(strings[R.string.settings_backup_export_too_large]) {
            ConfigBackupDocumentWriter(io, strings, maxBytes = 16).write(ByteArray(17))
        }

        assertTrue(io.events.isEmpty())
        assertTrue(io.stored!!.contentEquals("old".toByteArray()))
    }

    @Test
    fun emptyInputIsRefusedBeforeTouchingTarget() {
        val io = FakeDocumentIo("old".toByteArray())

        assertWriteFails(strings[R.string.settings_backup_write_selected_failed]) {
            ConfigBackupDocumentWriter(io, strings).write(ByteArray(0))
        }

        assertTrue(io.events.isEmpty())
        assertTrue(io.writes.isEmpty())
    }

    @Test
    fun unreadableExistingTargetIsRefusedWithoutWriting() {
        val old = "old".toByteArray()
        val io = FakeDocumentIo(old)
        io.snapshotFailure = IOException("permission denied")

        assertWriteFails(strings[R.string.settings_backup_export_target_unreadable]) {
            ConfigBackupDocumentWriter(io, strings).write(validContainer())
        }

        assertEquals(listOf("snapshot"), io.events)
        assertTrue(io.writes.isEmpty())
        assertTrue(io.stored!!.contentEquals(old))

        val denied = FakeDocumentIo(old)
        denied.snapshotFailure = SecurityException("denied")
        assertWriteFails(strings[R.string.settings_backup_export_target_unreadable]) {
            ConfigBackupDocumentWriter(denied, strings).write(validContainer())
        }
        assertEquals(listOf("snapshot"), denied.events)
    }

    @Test
    fun targetUntouchedFailureReportsPlainExportFailureWithoutRestore() {
        val old = "old target".toByteArray()
        val io = FakeDocumentIo(old)
        io.writeHandler = { _, _, _ ->
            throw ConfigBackupTargetUntouchedException(UnsupportedOperationException("wt not supported"))
        }

        val failure = assertWriteFails(
            strings.format(R.string.settings_backup_export_failed, "wt not supported")
        ) {
            ConfigBackupDocumentWriter(io, strings).write(validContainer())
        }

        assertEquals("wt not supported", failure.cause?.message)
        assertEquals(listOf("snapshot", "write"), io.events)
        assertEquals(1, io.writes.size)
        assertTrue(io.stored!!.contentEquals(old))
    }

    @Test
    fun validateContainerReportsHeaderErrorsWithoutDerivingAKey() {
        ConfigBackupCrypto.validateContainer(validContainer(), strings)

        assertEquals(
            strings[R.string.settings_backup_container_incomplete],
            assertThrows(ConfigBackupException::class.java) {
                ConfigBackupCrypto.validateContainer(ByteArray(48), strings)
            }.message
        )
        assertEquals(
            strings[R.string.settings_backup_magic_mismatch],
            assertThrows(ConfigBackupException::class.java) {
                ConfigBackupCrypto.validateContainer(validContainer(magic = "XOTEROOD-BACKUP"), strings)
            }.message
        )
        assertEquals(
            strings[R.string.settings_backup_format_version_unsupported],
            assertThrows(ConfigBackupException::class.java) {
                ConfigBackupCrypto.validateContainer(validContainer(version = 2), strings)
            }.message
        )
        for (iterations in listOf(9_999, 1_000_001)) {
            assertEquals(
                strings[R.string.settings_backup_header_invalid],
                assertThrows(ConfigBackupException::class.java) {
                    ConfigBackupCrypto.validateContainer(validContainer(iterations = iterations), strings)
                }.message
            )
        }
    }

    private fun assertWriteFails(
        expectedMessage: String,
        block: () -> Unit
    ): ConfigBackupException {
        val failure = assertThrows(ConfigBackupException::class.java) { block() }
        assertEquals(expectedMessage, failure.message)
        return failure
    }

    /** A header-valid container without the 600,000 PBKDF2 iterations a real export costs. */
    private fun validContainer(
        ciphertextSize: Int = 32,
        version: Byte = 1,
        iterations: Int = 10_000,
        magic: String = "ZOTEROOD-BACKUP"
    ): ByteArray {
        val buffer = ByteBuffer.allocate(magic.length + 1 + 4 + 16 + 12 + ciphertextSize)
        buffer.put(magic.toByteArray(Charsets.US_ASCII))
        buffer.put(version)
        buffer.putInt(iterations)
        buffer.put(ByteArray(16) { (it + 1).toByte() })
        buffer.put(ByteArray(12) { (it + 0x10).toByte() })
        buffer.put(ByteArray(ciphertextSize) { (it * 7 + 3).toByte() })
        return buffer.array()
    }

    private class FakeDocumentIo(initial: ByteArray? = null) : ConfigBackupDocumentIo {
        val events = mutableListOf<String>()
        val writes = mutableListOf<ByteArray>()
        var stored: ByteArray? = initial?.copyOf()
        var snapshotFailure: Exception? = null
        var snapshotMaxBytesSeen: Int? = null
        var writeHandler: (call: Int, bytes: ByteArray, current: ByteArray?) -> ByteArray =
            { _, bytes, _ -> bytes.copyOf() }
        var readBackFailure: Exception? = null
        var readBackMaxBytesSeen: Int? = null
        var readBackHandler: (call: Int, stored: ByteArray) -> ByteArray =
            { _, current -> current }
        private var writeCalls = 0
        private var readBackCalls = 0

        override fun snapshot(maxBytes: Int): ConfigBackupExistingContent {
            events += "snapshot"
            snapshotMaxBytesSeen = maxBytes
            snapshotFailure?.let { throw it }
            val current = stored ?: return ConfigBackupExistingContent.None
            if (current.size > maxBytes) return ConfigBackupExistingContent.TooLarge
            return if (current.isEmpty()) {
                ConfigBackupExistingContent.None
            } else {
                ConfigBackupExistingContent.Content(current.copyOf())
            }
        }

        override fun writeTruncating(bytes: ByteArray) {
            events += "write"
            writes += bytes.copyOf()
            val call = writeCalls++
            stored = writeHandler(call, bytes, stored)
        }

        override fun readBack(maxBytes: Int): ByteArray {
            events += "readBack"
            readBackMaxBytesSeen = maxBytes
            readBackFailure?.let { throw it }
            val current = stored ?: throw IOException("no stored content")
            if (current.size > maxBytes) throw IOException("stored content exceeds $maxBytes bytes")
            val call = readBackCalls++
            return readBackHandler(call, current.copyOf())
        }
    }
}
