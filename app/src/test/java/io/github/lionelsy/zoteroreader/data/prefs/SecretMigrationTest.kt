package io.github.lionelsy.zoteroreader.data.prefs

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.charset.Charset
import java.nio.file.Files
import java.security.KeyStoreException
import java.security.ProviderException
import java.security.UnrecoverableKeyException

private fun fullEntries(): Map<String, SecretEntry> = linkedMapOf(
    "zotero_api_key" to SecretEntry.Text("zotero-api-key-秘密🔑"),
    "onedrive_access_token" to SecretEntry.Text("access-token-Abc123-SecretValue"),
    "onedrive_refresh_token" to SecretEntry.Text("refresh-token-Xyz789-SecretValue"),
    "onedrive_token_expires_at" to SecretEntry.Number(Long.MIN_VALUE),
    "onedrive_sign_in_attempt_at" to SecretEntry.Number(0L),
    "onedrive_pkce_verifier" to SecretEntry.Text(""),
    "onedrive_oauth_state" to SecretEntry.Text("oauth-state-SecretValue"),
    "onedrive_oauth_state_created_at" to SecretEntry.Number(Long.MAX_VALUE),
    "onedrive_account_email" to SecretEntry.Text("secret-user@example.com-邮箱"),
    "onedrive_account_display_name" to SecretEntry.Text("显示名 SecretValue")
)

/** Builds a [UnrecoverableKeyException] with a cause without the non-existent two-argument constructor. */
private fun ureFailure(message: String, cause: Throwable): UnrecoverableKeyException =
    UnrecoverableKeyException(message).also { it.initCause(cause) }

/**
 * JVM behaviour of the legacy EncryptedSharedPreferences container migration.
 *
 * Every production type involved is resolved at run time through [SecretMigrationBridge], so the
 * red tests compile on the branch before the migration exists and fail with an [AssertionError]
 * naming the missing contract. The fakes cover the legacy reader, the new container target, the
 * legacy destroyer and the regular-preferences store; the tests pin the commit protocol
 * (durable marker=false -> write -> readback -> durable marker=true -> delete legacy), marker and
 * old-wipe ownership, corrupt/missing keyset prechecks, retries, rollbacks, and sanitized results.
 */
class SecretMigrationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val strings = ResourceFileAppStrings()

    // ---------------------------------------------------------------------------------------
    // Fixtures and fakes
    // ---------------------------------------------------------------------------------------

    private class FakeGeneralStore(val events: MutableList<String>) : GeneralPrefsStore {
        val strings = HashMap<String, String>()
        val longs = HashMap<String, Long>()
        val booleans = HashMap<String, Boolean>()

        var refuseDurable: (String, Boolean) -> Boolean = { _, _ -> false }
        var durableThrows: (String, Boolean) -> Boolean = { _, _ -> false }
        var getBooleanThrows: (String) -> Boolean = { false }

        fun seedBoolean(key: String, value: Boolean) {
            booleans[key] = value
        }

        override fun getString(key: String): String? = strings[key]

        override fun putString(key: String, value: String?) {
            if (value == null) strings.remove(key) else strings[key] = value
        }

        override fun getLong(key: String, defaultValue: Long): Long = longs[key] ?: defaultValue

        override fun putLong(key: String, value: Long) {
            longs[key] = value
        }

        override fun getBoolean(key: String, defaultValue: Boolean): Boolean {
            if (getBooleanThrows(key)) throw IllegalStateException("general preferences read failed")
            return booleans[key] ?: defaultValue
        }

        override fun putBoolean(key: String, value: Boolean) {
            events += "queued:$key=$value"
            booleans[key] = value
        }

        override fun putBooleanDurable(key: String, value: Boolean): Boolean {
            events += "durable:$key=$value"
            if (durableThrows(key, value)) throw IllegalStateException("general preferences are broken")
            if (refuseDurable(key, value)) return false
            booleans[key] = value
            return true
        }

        override fun removeKeys(vararg keys: String) {
            keys.forEach {
                strings.remove(it)
                longs.remove(it)
                booleans.remove(it)
            }
        }
    }

    private class FakeReader(val events: MutableList<String>) {
        var existsResult: Boolean = true
        var existsFailure: Throwable? = null
        var entries: Map<String, SecretEntry> = emptyMap()
        var readFailure: Throwable? = null
        var readFailuresRemaining: Int = 0
        var readFailureSupplier: () -> Throwable = { ProviderException("transient legacy read") }
        var artifactsOverride: Boolean? = null

        var existsCalls: Int = 0
        var readCalls: Int = 0

        val proxy: Any by lazy {
            SecretMigrationBridge.legacyReaderProxy(
                exists = {
                    existsCalls++
                    events += "reader.exists"
                    existsFailure?.let { throw it }
                    existsResult
                },
                readKnownEntries = {
                    readCalls++
                    events += "reader.read"
                    if (readFailuresRemaining > 0) {
                        readFailuresRemaining--
                        throw readFailureSupplier()
                    }
                    readFailure?.let { throw it }
                    entries.toMap()
                },
                artifactsPresent = {
                    existsFailure?.let { throw it }
                    artifactsOverride ?: existsResult
                },
                readableArtifactsPresent = {
                    existsFailure?.let { throw it }
                    artifactsOverride ?: existsResult
                }
            )
        }
    }

    private class FakeTarget(val events: MutableList<String>) {
        var present: Boolean = false
        var stored: Map<String, SecretEntry> = emptyMap()

        var readFailure: Throwable? = null
        var readFailuresRemaining: Int = 0
        var readFailureSupplier: () -> Throwable = { ProviderException("transient target read") }
        var readResultOverride: Map<String, SecretEntry>? = null

        var writeFailure: Throwable? = null
        var writeFailuresRemaining: Int = 0
        var writeFailureSupplier: () -> Throwable = { ProviderException("transient target write") }

        var deleteSucceeds: Boolean = true
        var deleteFailure: Throwable? = null

        var existsCalls: Int = 0
        var readCalls: Int = 0
        var writeCalls: Int = 0
        var deleteCalls: Int = 0

        val proxy: Any by lazy {
            SecretMigrationBridge.migrationTargetProxy(
                exists = {
                    existsCalls++
                    events += "target.exists"
                    present
                },
                readAllEntries = {
                    readCalls++
                    events += "target.read"
                    if (readFailuresRemaining > 0) {
                        readFailuresRemaining--
                        throw readFailureSupplier()
                    }
                    readFailure?.let { throw it }
                    readResultOverride ?: stored.toMap()
                },
                writeEntriesAtomically = { entries ->
                    writeCalls++
                    events += "target.write"
                    if (writeFailuresRemaining > 0) {
                        writeFailuresRemaining--
                        throw writeFailureSupplier()
                    }
                    writeFailure?.let { throw it }
                    stored = entries.toMap()
                    present = true
                },
                deleteNewContainer = {
                    deleteCalls++
                    events += "target.delete"
                    deleteFailure?.let { throw it }
                    if (deleteSucceeds) {
                        present = false
                        stored = emptyMap()
                    }
                    deleteSucceeds
                }
            )
        }
    }

    private class FakeDestroyer(
        private val reader: FakeReader,
        private val events: MutableList<String>
    ) {
        var calls: Int = 0
        var result: () -> ContainerDestruction = {
            ContainerDestruction(filesGone = true, keyDeleted = true)
        }

        val deleter: () -> ContainerDestruction = {
            calls++
            events += "destroyer"
            val outcome = result()
            if (outcome.filesGone && outcome.keyDeleted) {
                reader.existsResult = false
            }
            outcome
        }
    }

    private class Harness(
        entries: Map<String, SecretEntry> = fullEntries(),
        legacyExists: Boolean = true,
        targetPresent: Boolean = false,
        targetStored: Map<String, SecretEntry> = emptyMap(),
        val delaysMs: List<Long> = emptyList(),
        marker: Boolean? = null
    ) {
        val events = mutableListOf<String>()
        val sleeps = mutableListOf<Long>()
        val retryMessages = mutableListOf<String>()
        val nonFatalMessages = mutableListOf<String>()

        val markerKey: String = SecretMigrationBridge.verifiedMarkerKey()
        val keyKey: String = SecretMigrationBridge.keyConstant()
        val cleanupKey: String = SecretMigrationBridge.legacyCleanupKey()
        val newKey: String = SecretMigrationBridge.newContainerWipeKey()

        val general = FakeGeneralStore(events)
        val reader = FakeReader(events).apply {
            existsResult = legacyExists
            this.entries = entries
        }
        val target = FakeTarget(events).apply {
            present = targetPresent
            stored = targetStored
        }
        val destroyer = FakeDestroyer(reader, events)

        private val legacyWipe: PendingContainerWipe
        private val legacyCleanup: PendingContainerWipe

        init {
            if (marker != null) general.seedBoolean(markerKey, marker)
            legacyWipe = SecretMigrationBridge.pendingWipe(
                generalStore = general,
                recordKey = keyKey,
                delaysMs = delaysMs,
                sleep = { sleeps += it },
                onRetry = { retryMessages += "legacy-wipe-retry:${it.javaClass.simpleName}" }
            )
            legacyCleanup = SecretMigrationBridge.pendingWipe(
                generalStore = general,
                recordKey = cleanupKey,
                delaysMs = delaysMs,
                sleep = { sleeps += it },
                onRetry = { retryMessages += "legacy-cleanup-retry:${it.javaClass.simpleName}" }
            )
        }

        fun newMigration(
            delays: List<Long> = delaysMs,
            readerProxy: Any = reader.proxy,
            targetProxy: Any = target.proxy,
            deleter: () -> ContainerDestruction = destroyer.deleter
        ): Any = SecretMigrationBridge.createMigration(
            legacyReader = readerProxy,
            target = targetProxy,
            destroyLegacyContainer = deleter,
            legacyWipe = legacyWipe,
            legacyCleanup = legacyCleanup,
            newActiveWipeRecorded = { general.getBoolean(newKey, false) },
            generalStore = general,
            delaysMs = delays,
            sleep = { sleeps += it },
            onRetry = { retryMessages += "migration-retry:${it.javaClass.simpleName}" },
            recordNonFatal = { nonFatalMessages += "nonfatal:${it.javaClass.simpleName}" }
        )

        fun migrate(
            delays: List<Long> = delaysMs,
            readerProxy: Any = reader.proxy,
            targetProxy: Any = target.proxy,
            deleter: () -> ContainerDestruction = destroyer.deleter
        ): Any = SecretMigrationBridge.migrate(
            newMigration(delays, readerProxy, targetProxy, deleter)
        )
    }

    private class FakeFilesContext(private val root: File) : ContextWrapper(null) {
        override fun getApplicationInfo(): ApplicationInfo {
            val info = ApplicationInfo()
            ApplicationInfo::class.java.getField("dataDir").set(info, root.absolutePath)
            return info
        }

        override fun getDataDir(): File = root

        override fun getApplicationContext(): Context = this

        override fun getPackageName(): String = "io.github.lionelsy.zoteroreader"
    }

    /** Counts the actual atomic writes and deletes on a real container storage. */
    private class CountingStorage(private val delegate: SecretContainerStorage) : SecretContainerStorage {
        var writeCount: Int = 0
            private set
        var deleteCount: Int = 0
            private set

        override fun exists(): Boolean = delegate.exists()

        override fun read(): ByteArray? = delegate.read()

        override fun writeAtomically(bytes: ByteArray) {
            writeCount++
            delegate.writeAtomically(bytes)
        }

        override fun delete(): Boolean {
            deleteCount++
            return delegate.delete()
        }
    }

    /** A storage whose deletion is refused, so a rollback cannot remove a corrupt target. */
    private class RefusingDeleteStorage(private val delegate: SecretContainerStorage) : SecretContainerStorage {
        var deleteCount: Int = 0
            private set

        override fun exists(): Boolean = delegate.exists()

        override fun read(): ByteArray? = delegate.read()

        override fun writeAtomically(bytes: ByteArray) {
            delegate.writeAtomically(bytes)
        }

        override fun delete(): Boolean {
            deleteCount++
            return false
        }
    }

    /** A storage that turns every read after the first write into garbage header bytes. */
    private class CorruptAfterWriteStorage(private val delegate: SecretContainerStorage) : SecretContainerStorage {
        var writeCount: Int = 0
            private set
        var deleteCount: Int = 0
            private set

        override fun exists(): Boolean = delegate.exists()

        override fun read(): ByteArray? = if (writeCount > 0) ByteArray(8) else delegate.read()

        override fun writeAtomically(bytes: ByteArray) {
            writeCount++
            delegate.writeAtomically(bytes)
        }

        override fun delete(): Boolean {
            deleteCount++
            return delegate.delete()
        }
    }

    // ---------------------------------------------------------------------------------------
    // Shared expectations
    // ---------------------------------------------------------------------------------------

    private fun secretKeyNames(): List<String> = listOf(
        "zotero_api_key",
        "onedrive_access_token",
        "onedrive_refresh_token",
        "onedrive_token_expires_at",
        "onedrive_sign_in_attempt_at",
        "onedrive_pkce_verifier",
        "onedrive_oauth_state",
        "onedrive_oauth_state_created_at",
        "onedrive_account_email",
        "onedrive_account_display_name"
    )

    private fun secretValues(): List<String> = fullEntries().values.mapNotNull { entry ->
        when (entry) {
            is SecretEntry.Text -> entry.value.takeIf { it.isNotEmpty() }
            is SecretEntry.Number -> null
        }
    }

    private fun assertNoSecretMaterial(text: String) {
        secretKeyNames().forEach { key ->
            assertFalse("result text leaked credential key name $key: $text", text.contains(key))
        }
        secretValues().forEach { value ->
            assertFalse("result text leaked credential plaintext $value: $text", text.contains(value))
        }
    }

    private fun assertSanitized(result: Any) {
        assertNoSecretMaterial(result.toString())
        SecretMigrationBridge.errorType(result)?.let { assertNoSecretMaterial(it) }
        SecretMigrationBridge.legacyCleanup(result)?.let { assertNoSecretMaterial(it.toString()) }
    }

    private fun assertSanitizedMessages(harness: Harness) {
        harness.retryMessages.forEach { assertNoSecretMaterial(it) }
        harness.nonFatalMessages.forEach { assertNoSecretMaterial(it) }
    }

    private fun protocolEvents(harness: Harness): List<String> = harness.events.filter { event ->
        event == "target.write" ||
            event == "target.read" ||
            event == "destroyer" ||
            event == "durable:${harness.markerKey}=false" ||
            event == "durable:${harness.markerKey}=true"
    }

    private fun expectFailure(block: () -> Unit): Throwable {
        try {
            block()
        } catch (error: Throwable) {
            return error
        }
        throw AssertionError("Expected an exception")
    }

    // ---------------------------------------------------------------------------------------
    // (a) Old KEY ownership on first launch after upgrade
    // ---------------------------------------------------------------------------------------

    @Test
    fun oldKeyWipeIsDestroyedAsLegacyNotMigrated() {
        val h = Harness()
        h.general.seedBoolean(h.keyKey, true)

        val result = h.migrate()

        assertEquals(
            "a finished legacy wipe leaves no legacy container to migrate",
            "NO_LEGACY",
            SecretMigrationBridge.statusName(result)
        )
        assertFalse(
            "the old pending-wipe record is cleared once the legacy container is destroyed",
            h.general.getBoolean(h.keyKey, false)
        )
        assertFalse("this is not the new container wipe record", h.general.getBoolean(h.newKey, false))
        assertEquals("the legacy destroyer runs once", 1, h.destroyer.calls)
        assertEquals("no old value may be written into the new target", 0, h.target.writeCalls)
        assertEquals("the legacy container may not be read for migration", 0, h.reader.readCalls)
        assertEquals("nothing may be migrated into the new target", 0, h.target.stored.size)
        assertFalse("the new target must not be created", h.target.present)
        assertSanitized(result)
        assertSanitizedMessages(h)
    }

    @Test
    fun oldKeyWipeFailureReturnsUnfinishedWithoutTouchingTargetOrMarker() {
        val h = Harness(delaysMs = listOf(10L, 20L))
        h.general.seedBoolean(h.keyKey, true)
        h.destroyer.result = { ContainerDestruction(filesGone = false, keyDeleted = false) }

        val result = h.migrate()

        assertEquals(
            "an unfinished old wipe blocks everything before migration",
            "LEGACY_WIPE_UNFINISHED",
            SecretMigrationBridge.statusName(result)
        )
        assertTrue("the old record stays on the disk", h.general.getBoolean(h.keyKey, false))
        assertEquals("one attempt plus one after each wait", 3, h.destroyer.calls)
        assertEquals(listOf(10L, 20L), h.sleeps)
        assertEquals("the target must not even be probed", 0, h.target.existsCalls)
        assertEquals(0, h.target.readCalls)
        assertEquals(0, h.target.writeCalls)
        assertEquals(0, h.target.deleteCalls)
        assertEquals("the legacy container is not read either", 0, h.reader.readCalls)
        assertEquals(0, h.reader.existsCalls)
        assertFalse("the verified marker must not be set", h.general.getBoolean(h.markerKey, false))
        assertFalse(
            "the verified marker must not be written true",
            h.events.any { it == "durable:${h.markerKey}=true" }
        )
        assertFalse("the new wipe record is untouched", h.general.getBoolean(h.newKey, false))
        assertNotNull("the failed destruction outcome is reported", SecretMigrationBridge.legacyCleanup(result))
        assertFalse(SecretMigrationBridge.verifiedMarkerSet(result))
        assertSanitized(result)
        assertSanitizedMessages(h)
    }

    @Test
    fun newContainerWipeRecordBlocksBeforeReadingLegacyOrTouchingTarget() {
        val h = Harness()
        h.general.seedBoolean(h.newKey, true)

        val result = h.migrate()

        assertEquals(
            "a pending new-container wipe blocks migration until it is finished",
            "BLOCKED_BY_PENDING_WIPE",
            SecretMigrationBridge.statusName(result)
        )
        assertEquals("the legacy reader must not be asked whether it exists", 0, h.reader.existsCalls)
        assertEquals("the legacy container must not be read", 0, h.reader.readCalls)
        assertEquals(0, h.target.existsCalls)
        assertEquals(0, h.target.readCalls)
        assertEquals(0, h.target.writeCalls)
        assertEquals(0, h.target.deleteCalls)
        assertEquals("the legacy destroyer must not run", 0, h.destroyer.calls)
        assertFalse(h.general.getBoolean(h.keyKey, false))
        assertTrue("the new-container record stays until its own destroyer finishes it", h.general.getBoolean(h.newKey, false))
        assertFalse("the verified marker is not touched", h.events.any { it == "durable:${h.markerKey}=true" })
        assertFalse(h.general.getBoolean(h.markerKey, false))
        assertSanitized(result)
    }

    @Test
    fun legacyCleanupRecordIsFinishedBeforeMigrationOrBlocksAsCleanupPending() {
        val failing = Harness(delaysMs = listOf(5L))
        failing.general.seedBoolean(failing.cleanupKey, true)
        failing.destroyer.result = { ContainerDestruction(filesGone = false, keyDeleted = false) }

        val blocked = failing.migrate()

        assertEquals(
            "an unfinished legacy cleanup blocks migration",
            "LEGACY_CLEANUP_PENDING",
            SecretMigrationBridge.statusName(blocked)
        )
        assertTrue("the cleanup record is kept on failure", failing.general.getBoolean(failing.cleanupKey, true))
        assertEquals("one attempt plus one after each wait", 2, failing.destroyer.calls)
        assertEquals(0, failing.target.writeCalls)
        assertEquals(0, failing.reader.readCalls)
        assertFalse(failing.general.getBoolean(failing.keyKey, false))
        assertFalse(failing.general.getBoolean(failing.newKey, false))
        assertFalse("no marker true on a blocked cleanup", failing.events.any { it == "durable:${failing.markerKey}=true" })
        assertSanitized(blocked)

        val succeeding = Harness()
        succeeding.general.seedBoolean(succeeding.cleanupKey, true)

        val cleaned = succeeding.migrate()

        assertEquals(
            "with the cleanup finished and no legacy left, the launch proceeds",
            "NO_LEGACY",
            SecretMigrationBridge.statusName(cleaned)
        )
        assertFalse(succeeding.general.getBoolean(succeeding.cleanupKey, false))
        assertEquals(1, succeeding.destroyer.calls)
        assertEquals(0, succeeding.target.writeCalls)
        assertEquals(0, succeeding.reader.readCalls)
        assertSanitized(cleaned)
    }

    // ---------------------------------------------------------------------------------------
    // (b) Read-only legacy XML precheck
    // ---------------------------------------------------------------------------------------

    private fun legacyXmlPath(root: File): File =
        File(root, "shared_prefs/${AppPreferences.SECRET_PREFS_NAME}.xml")

    private fun writeLegacyXml(root: File, content: String): File =
        writeLegacyXmlBytes(root, content.toByteArray(Charsets.UTF_8))

    private fun writeLegacyXmlBytes(root: File, bytes: ByteArray): File {
        val file = legacyXmlPath(root)
        file.parentFile?.mkdirs()
        file.writeBytes(bytes)
        return file
    }

    private fun strongEncryptedKeysetHex(): String =
        "12300102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f202122232425262728292a2b2c2d2e2f301a4208959aef3a123b0a30747970652e676f6f676c65617069732e636f6d2f676f6f676c652e63727970746f2e74696e6b2e41657347636d4b6579100118959aef3a2001"

    private fun weakEncryptedKeysetHex(): String = "1201781a00"

    private fun keysetXml(keyKeyset: String?, valueKeyset: String?): String {
        val builder = StringBuilder("<map>")
        if (keyKeyset != null) {
            builder.append("<string name=\"__androidx_security_crypto_encrypted_prefs_key_keyset__\">")
                .append(keyKeyset)
                .append("</string>")
        }
        if (valueKeyset != null) {
            builder.append("<string name=\"__androidx_security_crypto_encrypted_prefs_value_keyset__\">")
                .append(valueKeyset)
                .append("</string>")
        }
        builder.append("</map>")
        return builder.toString()
    }

    @Test
    fun corruptMissingBlankOrWrongTypeLegacyKeysetsFailAsConfirmedCorruptWithoutChangingXml() {
        val validish = strongEncryptedKeysetHex()
        val variants = listOf(
            "missing value keyset" to keysetXml(validish, null),
            "missing key keyset" to keysetXml(null, validish),
            "blank value keyset" to keysetXml(validish, "   "),
            "blank key keyset" to keysetXml("\n\t", validish),
            "corrupt keyset content" to keysetXml("@@@not-a-keyset@@@", "@@@not-a-keyset@@@"),
            "plaintext JSON keyset" to keysetXml(
                "{\"primaryKeyId\":1,\"key\":[{\"keyData\":{}}]}",
                validish
            ),
            "wrong element type" to
                "<map><string name=\"__androidx_security_crypto_encrypted_prefs_key_keyset__\">$validish</string>" +
                "<int name=\"__androidx_security_crypto_encrypted_prefs_value_keyset__\" value=\"1\" /></map>",
            "truncated xml" to "<map><string name=\"__androidx_security_crypto_encrypted_prefs_key_keyset__\">"
        )

        for ((label, content) in variants) {
            val root = tempFolder.newFolder(label.replace(' ', '_'))
            val file = writeLegacyXml(root, content)
            val before = file.readBytes()
            val reader = SecretMigrationBridge.androidLegacyReader(FakeFilesContext(root))

            assertTrue("reader.exists() must see the fixture: $label", SecretMigrationBridge.readerExists(reader))
            val error = expectFailure { SecretMigrationBridge.readerReadKnownEntries(reader) }

            assertEquals(
                "precheck failure must be confirmed corruption: $label",
                SecretFailureKind.CONFIRMED_CORRUPT,
                SecretFailureClassifier.classify(error)
            )
            assertTrue("precheck error must be the container corruption type: $label", SecretV2.isCorruption(error))
            assertArrayEquals("old XML bytes must not change on $label", before, file.readBytes())
            assertFalse("no backup file may be created on $label", File(file.path + ".bak").exists())
            assertNoSecretMaterial(error.toString())
        }
    }

    @Test
    fun noLegacyXmlCreatesNoLegacyFileAndReadsNothing() {
        val root = tempFolder.newFolder("fresh-data")
        val reader = SecretMigrationBridge.androidLegacyReader(FakeFilesContext(root))

        assertFalse("no legacy XML means nothing to migrate", SecretMigrationBridge.readerExists(reader))
        assertTrue(
            "an absent legacy container yields no entries and touches no old API",
            SecretMigrationBridge.readerReadKnownEntries(reader).isEmpty()
        )
        assertFalse("no legacy XML file may be created", legacyXmlPath(root).exists())
        assertFalse("no legacy backup may be created", File(legacyXmlPath(root).path + ".bak").exists())
    }

    @Test
    fun migrationWithPrecheckCorruptReaderNeverWritesTargetAndCleansRecordStyle() {
        val h = Harness()
        h.reader.readFailure = SecretContainerCorruptedException(
            "Corrupted secret container: legacy keysets are missing or invalid"
        )

        val result = h.migrate()

        assertEquals("LEGACY_CORRUPT", SecretMigrationBridge.statusName(result))
        assertEquals("corrupt legacy is read exactly once", 1, h.reader.readCalls)
        assertTrue("confirmed corruption must not retry with sleeps", h.sleeps.isEmpty())
        assertEquals("nothing may be written to the new target", 0, h.target.writeCalls)
        assertEquals("nothing may be read from or deleted in the new target", 0, h.target.readCalls)
        assertEquals(0, h.target.deleteCalls)
        assertEquals("the old container is cleaned through the legacy destroyer", 1, h.destroyer.calls)
        assertFalse("the cleanup record is cleared after success", h.general.getBoolean(h.cleanupKey, false))
        assertFalse("the old pending wipe key is not touched", h.general.getBoolean(h.keyKey, false))
        assertFalse("the new wipe key is not touched", h.general.getBoolean(h.newKey, false))
        assertFalse("the verified marker must not be set", h.general.getBoolean(h.markerKey, false))
        val cleanupIndex = h.events.indexOf("destroyer")
        val recordIndex = h.events.indexOf("durable:${h.cleanupKey}=true")
        assertTrue("the cleanup record must be written before the legacy destroyer", recordIndex >= 0 && recordIndex < cleanupIndex)
        assertSanitized(result)
        assertSanitizedMessages(h)
    }

    // ---------------------------------------------------------------------------------------
    // (c) Unverified marker and commit protocol
    // ---------------------------------------------------------------------------------------

    @Test
    fun fullMigrationCommitsInStrictOrderAndIsLossless() {
        val h = Harness()
        val entries = fullEntries()

        val result = h.migrate()

        assertEquals("MIGRATED", SecretMigrationBridge.statusName(result))
        assertEquals(entries.size, SecretMigrationBridge.migratedEntryCount(result))
        assertTrue(SecretMigrationBridge.verifiedMarkerSet(result))
        assertFalse(SecretMigrationBridge.legacyCleanupPending(result))
        assertEquals("the new target holds exactly the legacy entries", entries, h.target.stored)
        assertEquals(
            "a single atomic write carries the whole batch",
            1,
            h.target.writeCalls
        )
        assertEquals("one readback call follows the write", 1, h.target.readCalls)
        assertEquals("the legacy container is destroyed once", 1, h.destroyer.calls)
        assertTrue("the verified marker is durable true", h.general.getBoolean(h.markerKey, false))
        assertFalse(h.general.getBoolean(h.keyKey, false))
        assertFalse(h.general.getBoolean(h.newKey, false))
        assertFalse(h.general.getBoolean(h.cleanupKey, false))
        assertEquals(
            "marker=false durable, write, readback, marker=true durable, then legacy delete",
            listOf(
                "durable:${h.markerKey}=false",
                "target.write",
                "target.read",
                "durable:${h.markerKey}=true",
                "destroyer"
            ),
            protocolEvents(h)
        )
        assertSanitized(result)
        assertSanitizedMessages(h)
    }

    @Test
    fun unverifiedMarkerWithExistingMismatchedTargetRewritesBeforeTrustingAnything() {
        val h = Harness(
            targetPresent = true,
            targetStored = mapOf("zotero_api_key" to SecretEntry.Text("stale-new-value")),
            marker = false
        )
        val entries = fullEntries()

        val result = h.migrate()

        assertNotEquals(
            "an unverified target must never be reported as already migrated",
            "ALREADY_MIGRATED",
            SecretMigrationBridge.statusName(result)
        )
        assertEquals("MIGRATED", SecretMigrationBridge.statusName(result))
        assertEquals(entries, h.target.stored)
        assertEquals(1, h.target.writeCalls)
        assertEquals(1, h.destroyer.calls)
        assertTrue(h.general.getBoolean(h.markerKey, false))
        assertEquals(
            listOf(
                "durable:${h.markerKey}=false",
                "target.write",
                "target.read",
                "durable:${h.markerKey}=true",
                "destroyer"
            ),
            protocolEvents(h)
        )
        assertSanitized(result)
    }

    @Test
    fun writeAfterCrashWithCompleteTargetStillRewritesAndVerifiesBeforeCommit() {
        val entries = fullEntries()
        val h = Harness(
            targetPresent = true,
            targetStored = entries,
            marker = false
        )

        val result = h.migrate()

        assertEquals("MIGRATED", SecretMigrationBridge.statusName(result))
        assertEquals("the target is overwritten and verified even if it looks complete", 1, h.target.writeCalls)
        assertEquals(entries, h.target.stored)
        assertTrue(h.general.getBoolean(h.markerKey, false))
        assertEquals(1, h.destroyer.calls)
        assertEquals(
            "marker=false is ensured before rewriting an unverified target",
            listOf(
                "durable:${h.markerKey}=false",
                "target.write",
                "target.read",
                "durable:${h.markerKey}=true",
                "destroyer"
            ),
            protocolEvents(h)
        )
        assertSanitized(result)
    }

    @Test
    fun verificationFailureWithRollbackRefusalRequiresRewriteOnTheNextRun() {
        val h = Harness()
        val entries = fullEntries()
        h.target.readResultOverride = mapOf("zotero_api_key" to SecretEntry.Text("mismatched-readback"))
        h.target.deleteSucceeds = false

        val first = h.migrate()

        assertEquals("VERIFICATION_FAILED", SecretMigrationBridge.statusName(first))
        assertFalse("the refused rollback is reported", SecretMigrationBridge.rollbackSucceeded(first))
        assertFalse(SecretMigrationBridge.verifiedMarkerSet(first))
        assertFalse("marker=true must not be committed", h.events.any { it == "durable:${h.markerKey}=true" })
        assertFalse(h.general.getBoolean(h.markerKey, false))
        assertEquals("no legacy cleanup on verification failure", 0, h.destroyer.calls)
        assertTrue("the legacy container is intact", h.reader.existsResult)
        assertEquals(1, h.target.writeCalls)
        assertEquals(1, h.target.deleteCalls)
        assertTrue(
            "no cleanup delete and no marker true on the failed round",
            h.events.none { it == "destroyer" || it == "durable:${h.markerKey}=true" }
        )
        assertSanitized(first)

        // Next run: the rollback deletion still failed, the target is present and the marker is
        // still false. The migration must rewrite and reverify before committing and cleaning old.
        h.target.readResultOverride = null
        h.target.deleteSucceeds = true
        h.events.clear()

        val second = h.migrate()

        assertNotEquals("ALREADY_MIGRATED", SecretMigrationBridge.statusName(second))
        assertEquals("MIGRATED", SecretMigrationBridge.statusName(second))
        assertEquals("the unverified target is rewritten again", 2, h.target.writeCalls)
        assertEquals(entries, h.target.stored)
        assertTrue(h.general.getBoolean(h.markerKey, false))
        assertEquals(1, h.destroyer.calls)
        assertEquals(
            listOf(
                "durable:${h.markerKey}=false",
                "target.write",
                "target.read",
                "durable:${h.markerKey}=true",
                "destroyer"
            ),
            protocolEvents(h)
        )
        assertSanitized(second)
    }

    @Test
    fun repeatedVerificationFailureNeverCleansLegacyOrTrustsTarget() {
        val h = Harness()
        h.target.readResultOverride = mapOf("zotero_api_key" to SecretEntry.Text("always-mismatched"))
        h.target.deleteSucceeds = false

        repeat(2) {
            val result = h.migrate()
            assertEquals("VERIFICATION_FAILED", SecretMigrationBridge.statusName(result))
            assertSanitized(result)
            assertFalse(SecretMigrationBridge.verifiedMarkerSet(result))
            assertEquals("the legacy destroyer must not run", 0, h.destroyer.calls)
            assertFalse(h.general.getBoolean(h.markerKey, false))
            assertTrue(h.reader.existsResult)
            assertTrue(
                "marker=true must never be durable before readback matches",
                h.events.none { it == "durable:${h.markerKey}=true" }
            )
        }
        assertEquals("each round still writes because the target is unverified", 2, h.target.writeCalls)
    }

    @Test
    fun markerDurableFalseRefusalAbortsBeforeWritingTargetOrCleaningLegacy() {
        val h = Harness()
        h.general.refuseDurable = { key, value -> key == h.markerKey && !value }

        val result = h.migrate()

        assertEquals("TRANSIENT_FAILURE", SecretMigrationBridge.statusName(result))
        assertEquals("no target write may happen before marker=false is durable", 0, h.target.writeCalls)
        assertEquals(0, h.target.deleteCalls)
        assertEquals("no legacy cleanup may happen", 0, h.destroyer.calls)
        assertTrue("the legacy container stays intact", h.reader.existsResult)
        assertFalse(h.general.getBoolean(h.markerKey, false))
        assertFalse(SecretMigrationBridge.verifiedMarkerSet(result))
        assertSanitized(result)
    }

    @Test
    fun markerDurableTrueRefusalRollsBackVerifiesNothingAndKeepsLegacy() {
        val h = Harness()
        h.general.refuseDurable = { key, value -> key == h.markerKey && value }

        val result = h.migrate()

        val status = SecretMigrationBridge.statusName(result)
        assertTrue(
            "a refused marker=true must fail with a sanitized transient/verification status: $status",
            status == "TRANSIENT_FAILURE" || status == "VERIFICATION_FAILED"
        )
        assertFalse(SecretMigrationBridge.verifiedMarkerSet(result))
        assertTrue("the unverified new target is rolled back", h.target.deleteCalls >= 1)
        assertFalse("the rollback target is gone because deletion succeeds", h.target.present)
        assertEquals("no legacy cleanup may happen before marker=true is durable", 0, h.destroyer.calls)
        assertTrue("the legacy container stays intact", h.reader.existsResult)
        assertFalse(h.general.getBoolean(h.markerKey, false))
        assertSanitized(result)
    }

    @Test
    fun markerReadFailureKeepsTheVerifiedNewContainerAndLegacyIntact() {
        val newerValues: Map<String, SecretEntry> = mapOf(
            "zotero_api_key" to SecretEntry.Text("newer-api-key-SecretValue"),
            "onedrive_refresh_token" to SecretEntry.Text("newer-refresh-SecretValue")
        )
        val h = Harness(targetPresent = true, targetStored = newerValues, marker = true)
        h.general.getBooleanThrows = { it == h.markerKey }

        val result = h.migrate()

        assertEquals("TRANSIENT_FAILURE", SecretMigrationBridge.statusName(result))
        assertEquals("the verified new container keeps its newer values", newerValues, h.target.stored)
        assertEquals("nothing is written over the verified new container", 0, h.target.writeCalls)
        assertEquals("the verified new container is not read or rolled back", 0, h.target.readCalls)
        assertEquals(0, h.target.deleteCalls)
        assertEquals("legacy entries are not read on a marker read failure", 0, h.reader.readCalls)
        assertEquals("legacy cleanup must not run", 0, h.destroyer.calls)
        assertTrue("the legacy container stays intact", h.reader.existsResult)
        assertTrue("no marker may be written", h.events.none { it.startsWith("durable:") })
        h.general.getBooleanThrows = { false }
        assertTrue("the durable marker value is unchanged", h.general.getBoolean(h.markerKey, false))
        assertFalse(SecretMigrationBridge.verifiedMarkerSet(result))
        assertSanitized(result)
        assertSanitizedMessages(h)
    }

    @Test
    fun markerReadFailureBeforeFirstMigrationDoesNotOverwriteTheNewContainer() {
        val existing: Map<String, SecretEntry> =
            mapOf("zotero_api_key" to SecretEntry.Text("existing-new-SecretValue"))
        val h = Harness(targetPresent = true, targetStored = existing, marker = false)
        h.general.getBooleanThrows = { it == h.markerKey }

        val result = h.migrate()

        assertEquals("TRANSIENT_FAILURE", SecretMigrationBridge.statusName(result))
        assertEquals("existing new-container values are not replaced by legacy values", existing, h.target.stored)
        assertEquals("no target write may happen when the marker cannot be read", 0, h.target.writeCalls)
        assertEquals(0, h.target.readCalls)
        assertEquals(0, h.target.deleteCalls)
        assertEquals(0, h.reader.readCalls)
        assertEquals(0, h.destroyer.calls)
        assertTrue("the legacy container stays intact", h.reader.existsResult)
        assertTrue("no marker may be written", h.events.none { it.startsWith("durable:") })
        h.general.getBooleanThrows = { false }
        assertFalse(h.general.getBoolean(h.markerKey, false))
        assertFalse(SecretMigrationBridge.verifiedMarkerSet(result))
        assertSanitized(result)
        assertSanitizedMessages(h)
    }

    @Test
    fun markerReadFailureWithNoLegacyReturnsTransientWithoutWritingTheMarker() {
        val h = Harness(legacyExists = false)
        h.general.getBooleanThrows = { it == h.markerKey }

        val result = h.migrate()

        assertEquals("TRANSIENT_FAILURE", SecretMigrationBridge.statusName(result))
        assertTrue("no marker may be written", h.events.none { it.startsWith("durable:") })
        assertEquals(0, h.target.writeCalls)
        assertEquals(0, h.reader.readCalls)
        assertEquals(0, h.destroyer.calls)
        assertFalse(SecretMigrationBridge.verifiedMarkerSet(result))
        assertSanitized(result)
        assertSanitizedMessages(h)
    }

    // ---------------------------------------------------------------------------------------
    // (d)/(e) Retries, corruption, verified existing container, cleanup failures
    // ---------------------------------------------------------------------------------------

    @Test
    fun transientLegacyReadRetriesWithDelaysAndKeepsLegacyWhenExhausted() {
        val transient = ProviderException("keystore daemon restarted")
        val retrying = Harness(delaysMs = listOf(7L, 9L))
        retrying.reader.readFailuresRemaining = 2
        retrying.reader.readFailureSupplier = { transient }

        val migrated = retrying.migrate()

        assertEquals("MIGRATED", SecretMigrationBridge.statusName(migrated))
        assertEquals("one initial read plus two retries", 3, retrying.reader.readCalls)
        assertEquals(listOf(7L, 9L), retrying.sleeps)
        assertEquals(fullEntries(), retrying.target.stored)
        assertEquals(1, retrying.destroyer.calls)
        assertSanitized(migrated)
        assertSanitizedMessages(retrying)

        val exhausted = Harness(delaysMs = listOf(7L, 9L))
        exhausted.reader.readFailure = transient

        val failed = exhausted.migrate()

        assertEquals("TRANSIENT_FAILURE", SecretMigrationBridge.statusName(failed))
        assertEquals("one initial read plus one per delay", 3, exhausted.reader.readCalls)
        assertEquals(listOf(7L, 9L), exhausted.sleeps)
        assertEquals(0, exhausted.target.writeCalls)
        assertEquals(0, exhausted.destroyer.calls)
        assertTrue("the legacy container is kept for a later retry", exhausted.reader.existsResult)
        assertEquals(fullEntries(), exhausted.reader.entries)
        assertFalse(exhausted.general.getBoolean(exhausted.markerKey, false))
        assertSanitized(failed)
        assertSanitizedMessages(exhausted)
    }

    @Test
    fun transientWriteAndReadbackFailuresRetryWithDelaysAndKeepLegacyWhenExhausted() {
        val transient = ProviderException("transient storage failure")

        val writeRetry = Harness(delaysMs = listOf(7L, 9L))
        writeRetry.target.writeFailuresRemaining = 2
        writeRetry.target.writeFailureSupplier = { transient }

        val writeMigrated = writeRetry.migrate()

        assertEquals("MIGRATED", SecretMigrationBridge.statusName(writeMigrated))
        assertEquals("write is retried with the configured waits", 3, writeRetry.target.writeCalls)
        assertEquals(listOf(7L, 9L), writeRetry.sleeps)
        assertEquals(fullEntries(), writeRetry.target.stored)
        assertEquals(1, writeRetry.destroyer.calls)
        assertSanitized(writeMigrated)
        assertSanitizedMessages(writeRetry)

        val writeExhausted = Harness(delaysMs = listOf(7L, 9L))
        writeExhausted.target.writeFailure = transient

        val writeFailed = writeExhausted.migrate()

        assertEquals("TRANSIENT_FAILURE", SecretMigrationBridge.statusName(writeFailed))
        assertEquals(3, writeExhausted.target.writeCalls)
        assertEquals(listOf(7L, 9L), writeExhausted.sleeps)
        assertEquals(0, writeExhausted.destroyer.calls)
        assertTrue(writeExhausted.reader.existsResult)
        assertFalse(writeExhausted.general.getBoolean(writeExhausted.markerKey, false))
        assertSanitized(writeFailed)

        val readbackRetry = Harness(delaysMs = listOf(7L, 9L))
        readbackRetry.target.readFailuresRemaining = 2
        readbackRetry.target.readFailureSupplier = { transient }

        val readbackMigrated = readbackRetry.migrate()

        assertEquals("MIGRATED", SecretMigrationBridge.statusName(readbackMigrated))
        assertEquals(1, readbackRetry.target.writeCalls)
        assertEquals("one initial readback plus two retries", 3, readbackRetry.target.readCalls)
        assertEquals(listOf(7L, 9L), readbackRetry.sleeps)
        assertEquals(1, readbackRetry.destroyer.calls)
        assertTrue(readbackRetry.general.getBoolean(readbackRetry.markerKey, false))
        assertSanitized(readbackMigrated)
        assertSanitizedMessages(readbackRetry)

        val readbackExhausted = Harness(delaysMs = listOf(7L, 9L))
        readbackExhausted.target.readFailure = transient

        val readbackFailed = readbackExhausted.migrate()

        val readbackFailedStatus = SecretMigrationBridge.statusName(readbackFailed)
        assertTrue(
            "an exhausted readback must be reported as a sanitized failure: $readbackFailedStatus",
            readbackFailedStatus == "TRANSIENT_FAILURE" || readbackFailedStatus == "VERIFICATION_FAILED"
        )
        assertEquals(1, readbackExhausted.target.writeCalls)
        assertEquals(3, readbackExhausted.target.readCalls)
        assertEquals(listOf(7L, 9L), readbackExhausted.sleeps)
        assertEquals("no legacy cleanup when readback never succeeds", 0, readbackExhausted.destroyer.calls)
        assertTrue(readbackExhausted.reader.existsResult)
        assertFalse(readbackExhausted.general.getBoolean(readbackExhausted.markerKey, false))
        assertFalse(SecretMigrationBridge.verifiedMarkerSet(readbackFailed))
        assertSanitized(readbackFailed)
    }

    @Test
    fun partialKeysAndEmptyLegacyContainerAreHandled() {
        val partial: Map<String, SecretEntry> = mapOf(
            "zotero_api_key" to SecretEntry.Text("only-api-key-SecretValue"),
            "onedrive_token_expires_at" to SecretEntry.Number(-42L)
        )
        val partialHarness = Harness(entries = partial)

        val partialResult = partialHarness.migrate()

        assertEquals("MIGRATED", SecretMigrationBridge.statusName(partialResult))
        assertEquals(2, SecretMigrationBridge.migratedEntryCount(partialResult))
        assertEquals("only the keys that existed are migrated", partial, partialHarness.target.stored)
        assertEquals(1, partialHarness.target.writeCalls)
        assertEquals(1, partialHarness.destroyer.calls)
        assertTrue(partialHarness.general.getBoolean(partialHarness.markerKey, false))
        assertSanitized(partialResult)

        val emptyHarness = Harness(entries = emptyMap())

        val emptyResult = emptyHarness.migrate()

        assertEquals("MIGRATED", SecretMigrationBridge.statusName(emptyResult))
        assertEquals(0, SecretMigrationBridge.migratedEntryCount(emptyResult))
        assertEquals("an empty legacy container writes nothing to the new target", 0, emptyHarness.target.writeCalls)
        assertFalse("an empty legacy container must not create the new target", emptyHarness.target.present)
        assertTrue("the verified marker is committed for an empty legacy container", emptyHarness.general.getBoolean(emptyHarness.markerKey, false))
        assertEquals(1, emptyHarness.destroyer.calls)
        assertFalse(emptyHarness.general.getBoolean(emptyHarness.cleanupKey, false))
        assertFalse(emptyHarness.general.getBoolean(emptyHarness.keyKey, false))
        assertFalse(emptyHarness.general.getBoolean(emptyHarness.newKey, false))
        assertSanitized(emptyResult)

        val existingTarget: Map<String, SecretEntry> =
            mapOf("zotero_api_key" to SecretEntry.Text("already-new-SecretValue"))
        val existingHarness = Harness(
            entries = emptyMap(),
            targetPresent = true,
            targetStored = existingTarget
        )

        val existingResult = existingHarness.migrate()

        assertEquals(
            "an empty legacy container with a readable target keeps the target",
            existingTarget,
            existingHarness.target.stored
        )
        assertEquals("nothing may be written over the existing new target", 0, existingHarness.target.writeCalls)
        assertTrue(existingHarness.general.getBoolean(existingHarness.markerKey, false))
        assertEquals(1, existingHarness.destroyer.calls)
        assertSanitized(existingResult)
    }

    @Test
    fun verifiedMarkerWithExistingEmptyOrMissingTargetNeverBackfillsLegacy() {
        val targetValue: Map<String, SecretEntry> =
            mapOf("zotero_api_key" to SecretEntry.Text("newer-SecretValue"))

        val withValue = Harness(targetPresent = true, targetStored = targetValue, marker = true)
        val withValueResult = withValue.migrate()

        assertEquals("ALREADY_MIGRATED", SecretMigrationBridge.statusName(withValueResult))
        assertEquals(0, SecretMigrationBridge.migratedEntryCount(withValueResult))
        assertEquals("the committed target is authoritative", targetValue, withValue.target.stored)
        assertEquals(0, withValue.target.writeCalls)
        assertEquals("old values are never read once verified", 0, withValue.reader.readCalls)
        assertEquals(1, withValue.destroyer.calls)
        assertFalse(withValue.general.getBoolean(withValue.cleanupKey, false))
        assertSanitized(withValueResult)

        val empty = Harness(targetPresent = true, targetStored = emptyMap(), marker = true)
        val emptyResult = empty.migrate()

        assertEquals("ALREADY_MIGRATED", SecretMigrationBridge.statusName(emptyResult))
        assertTrue("a cleared new container stays cleared", empty.target.stored.isEmpty())
        assertEquals(0, empty.target.writeCalls)
        assertEquals(0, empty.reader.readCalls)
        assertEquals(1, empty.destroyer.calls)
        assertTrue("cleared/old values must not be resurrected", empty.general.getBoolean(empty.markerKey, false))
        assertSanitized(emptyResult)

        val missing = Harness(targetPresent = false, marker = true)
        val missingResult = missing.migrate()

        assertEquals("ALREADY_MIGRATED", SecretMigrationBridge.statusName(missingResult))
        assertEquals(0, SecretMigrationBridge.migratedEntryCount(missingResult))
        assertEquals("a destroyed new container must not be refilled from legacy", 0, missing.target.writeCalls)
        assertEquals("missing target is not read either", 0, missing.target.readCalls)
        assertEquals(0, missing.reader.readCalls)
        assertEquals(1, missing.destroyer.calls)
        assertFalse(missing.target.present)
        assertSanitized(missingResult)
    }

    @Test
    fun verifiedMarkerAfterCompletedCleanupMergesReappearedLegacyFromDowngrade() {
        val targetValue: Map<String, SecretEntry> = mapOf(
            "zotero_api_key" to SecretEntry.Text("before-downgrade-key"),
            "onedrive_account_email" to SecretEntry.Text("kept@example.com")
        )
        val downgradeValue: Map<String, SecretEntry> = mapOf(
            "zotero_api_key" to SecretEntry.Text("downgrade-key"),
            "onedrive_refresh_token" to SecretEntry.Text("downgrade-token")
        )
        val h = Harness(
            entries = downgradeValue,
            targetPresent = true,
            targetStored = targetValue,
            marker = true
        )
        h.general.seedBoolean(SECRET_STORE_LEGACY_CLEANUP_DONE_KEY, true)

        val result = h.migrate()

        assertEquals("MIGRATED", SecretMigrationBridge.statusName(result))
        assertEquals(2, SecretMigrationBridge.migratedEntryCount(result))
        val expected: Map<String, SecretEntry> = mapOf(
            "zotero_api_key" to SecretEntry.Text("downgrade-key"),
            "onedrive_account_email" to SecretEntry.Text("kept@example.com"),
            "onedrive_refresh_token" to SecretEntry.Text("downgrade-token")
        )
        assertEquals(
            "downgrade-era legacy entries must be merged over the verified container",
            expected,
            h.target.stored
        )
        assertEquals(1, h.target.writeCalls)
        assertEquals(2, h.target.readCalls)
        assertEquals(1, h.destroyer.calls)
        assertTrue(h.general.getBoolean(h.markerKey, false))
        assertFalse(h.general.getBoolean(h.cleanupKey, false))
        assertTrue(
            "cleanup completion stays recorded",
            h.general.getBoolean(SECRET_STORE_LEGACY_CLEANUP_DONE_KEY, false)
        )
        assertSanitized(result)
        assertSanitizedMessages(h)
    }

    @Test
    fun successfulMigrationRecordsCleanupCompletionOnlyWhenArtifactsAreGone() {
        val completed = Harness()
        val result = completed.migrate()
        assertEquals("MIGRATED", SecretMigrationBridge.statusName(result))
        assertTrue(
            "a fully cleaned migration records completion for later downgrade detection",
            completed.general.getBoolean(SECRET_STORE_LEGACY_CLEANUP_DONE_KEY, false)
        )

        val residue = Harness()
        residue.destroyer.result = {
            ContainerDestruction(filesGone = false, keyDeleted = true)
        }
        val residueResult = residue.migrate()
        assertEquals("MIGRATED", SecretMigrationBridge.statusName(residueResult))
        assertFalse(
            "a reported cleanup that left legacy artifacts must not mark completion",
            residue.general.getBoolean(SECRET_STORE_LEGACY_CLEANUP_DONE_KEY, false)
        )

        val fresh = Harness(legacyExists = false)
        val freshResult = fresh.migrate()
        assertEquals("NO_LEGACY", SecretMigrationBridge.statusName(freshResult))
        assertTrue(
            "a launch with no legacy artifacts also records cleanup completion",
            fresh.general.getBoolean(SECRET_STORE_LEGACY_CLEANUP_DONE_KEY, false)
        )
    }

    @Test
    fun verifiedMarkerWithCorruptOrTransientlyUnreadableTargetNeverBackfillsLegacy() {
        val corrupt = Harness(targetPresent = true, marker = true)
        corrupt.target.readFailure = SecretContainerCorruptedException("Corrupted secret container: bad tag")

        val corruptResult = corrupt.migrate()

        assertEquals("NEW_CONTAINER_CORRUPT", SecretMigrationBridge.statusName(corruptResult))
        assertEquals(0, corrupt.target.writeCalls)
        assertEquals(
            "a verified corrupt target must never be deleted and rebuilt",
            0,
            corrupt.target.deleteCalls
        )
        assertEquals("a corrupt target must not trigger legacy cleanup or backfill", 0, corrupt.destroyer.calls)
        assertEquals("old values are not read", 0, corrupt.reader.readCalls)
        assertTrue(corrupt.reader.existsResult)
        assertFalse(corrupt.general.getBoolean(corrupt.cleanupKey, false))
        assertTrue(
            "the verified marker must stay true when the target is corrupt",
            corrupt.general.getBoolean(corrupt.markerKey, false)
        )
        assertSanitized(corruptResult)

        val transient = Harness(targetPresent = true, marker = true, delaysMs = listOf(7L, 9L))
        transient.target.readFailure = ProviderException("transient target read")

        val transientResult = transient.migrate()

        assertEquals("TRANSIENT_FAILURE", SecretMigrationBridge.statusName(transientResult))
        assertEquals(3, transient.target.readCalls)
        assertEquals(listOf(7L, 9L), transient.sleeps)
        assertEquals(0, transient.target.writeCalls)
        assertEquals(
            "a verified transiently unreadable target must never be deleted and rebuilt",
            0,
            transient.target.deleteCalls
        )
        assertEquals(0, transient.destroyer.calls)
        assertEquals(0, transient.reader.readCalls)
        assertTrue(transient.reader.existsResult)
        assertTrue(
            "the verified marker must stay true when the target is unreadable",
            transient.general.getBoolean(transient.markerKey, false)
        )
        assertSanitized(transientResult)
    }

    @Test
    fun legacyCleanupFailureAfterCommitKeepsNewValuesAndRecordsOnlyLegacyCleanupKey() {
        val h = Harness(delaysMs = listOf(7L, 9L))
        h.destroyer.result = { ContainerDestruction(filesGone = false, keyDeleted = false) }
        val entries = fullEntries()

        val result = h.migrate()

        assertEquals("MIGRATED", SecretMigrationBridge.statusName(result))
        assertEquals(entries.size, SecretMigrationBridge.migratedEntryCount(result))
        assertTrue("the new container is verified and committed", SecretMigrationBridge.verifiedMarkerSet(result))
        assertTrue("the old cleanup is still pending", SecretMigrationBridge.legacyCleanupPending(result))
        assertEquals(entries, h.target.stored)
        assertTrue(h.general.getBoolean(h.markerKey, false))
        assertTrue("the cleanup record is on LEGACY_CLEANUP_KEY", h.general.getBoolean(h.cleanupKey, false))
        assertFalse("KEY stays untouched", h.general.getBoolean(h.keyKey, false))
        assertFalse("the new wipe key stays untouched", h.general.getBoolean(h.newKey, false))
        assertTrue("the legacy container remains for the retry", h.reader.existsResult)
        val recordIndex = h.events.indexOf("durable:${h.cleanupKey}=true")
        val deleteIndex = h.events.indexOf("destroyer")
        assertTrue(
            "the cleanup record is written before the failed deletion",
            recordIndex >= 0 && deleteIndex > recordIndex
        )
        assertNotNull(SecretMigrationBridge.legacyCleanup(result))
        assertSanitized(result)

        h.destroyer.result = { ContainerDestruction(filesGone = true, keyDeleted = true) }
        h.events.clear()
        val destroyerCallsBeforeRetry = h.destroyer.calls

        val second = h.migrate()

        assertEquals(
            "after the cleanup finishes there is no legacy left",
            "NO_LEGACY",
            SecretMigrationBridge.statusName(second)
        )
        assertEquals("the committed target is not rewritten by the cleanup retry", entries, h.target.stored)
        assertEquals(1, h.target.writeCalls)
        assertFalse("the cleanup record is cleared on success", h.general.getBoolean(h.cleanupKey, false))
        assertTrue(h.general.getBoolean(h.markerKey, false))
        assertFalse(h.general.getBoolean(h.keyKey, false))
        assertFalse(h.general.getBoolean(h.newKey, false))
        assertEquals(
            "the legacy container is destroyed by the retry",
            destroyerCallsBeforeRetry + 1,
            h.destroyer.calls
        )
        assertSanitized(second)
    }

    // ---------------------------------------------------------------------------------------
    // Residual legacy cleanup and old pending-wipe residue
    // ---------------------------------------------------------------------------------------

    @Test
    fun residualLegacyArtifactsWithoutMainXmlAreCleanedUpOnMigration() {
        val h = Harness(legacyExists = false)
        h.reader.existsResult = false
        h.reader.artifactsOverride = true
        h.reader.readFailure = AssertionError("legacy entries must not be read for residual cleanup")
        h.destroyer.result = { ContainerDestruction(filesGone = true, keyDeleted = true) }

        val result = h.migrate()

        assertEquals("NO_LEGACY", SecretMigrationBridge.statusName(result))
        assertEquals("the residual legacy artifacts are destroyed once", 1, h.destroyer.calls)
        val cleanup = SecretMigrationBridge.legacyCleanup(result)
        assertNotNull("the cleanup outcome must be reported", cleanup)
        assertTrue("the cleanup outcome must say the key was deleted", cleanup!!.keyDeleted)
        assertFalse(
            "no legacy cleanup is left pending after success",
            SecretMigrationBridge.legacyCleanupPending(result)
        )
        assertEquals("no legacy entry may be read for residual cleanup", 0, h.reader.readCalls)
        assertEquals(0, h.target.writeCalls)
        assertFalse(h.general.getBoolean(h.cleanupKey, false))
        assertFalse(h.general.getBoolean(h.keyKey, false))
        assertFalse(h.general.getBoolean(h.newKey, false))
        assertSanitized(result)
        assertSanitizedMessages(h)
    }

    @Test
    fun legacyWipeWithDeletedKeyButRemainingFilesIsNotMigratedAndCleansResidual() {
        val h = Harness()
        h.general.seedBoolean(h.keyKey, true)
        h.reader.existsResult = true
        h.reader.entries = fullEntries()
        h.reader.readFailure = UnrecoverableKeyException("Legacy secret master key is missing")
        var attempts = 0
        h.destroyer.result = {
            attempts++
            if (attempts == 1) {
                ContainerDestruction(filesGone = false, keyDeleted = true)
            } else {
                ContainerDestruction(filesGone = true, keyDeleted = true)
            }
        }

        val result = h.migrate()

        assertEquals("NO_LEGACY", SecretMigrationBridge.statusName(result))
        assertEquals("a wiped legacy container's entries must not be read", 0, h.reader.readCalls)
        assertEquals("the wipe plus the residual cleanup run", 2, h.destroyer.calls)
        assertFalse("the old wipe record is cleared", h.general.getBoolean(h.keyKey, false))
        assertFalse("the cleanup record is cleared", h.general.getBoolean(h.cleanupKey, false))
        assertNotNull("the cleanup result is reported", SecretMigrationBridge.legacyCleanup(result))
        assertFalse(SecretMigrationBridge.legacyCleanupPending(result))
        assertEquals(0, h.target.writeCalls)
        assertSanitized(result)
        assertSanitizedMessages(h)
    }

    // ---------------------------------------------------------------------------------------
    // Strengthened legacy XML precheck
    // ---------------------------------------------------------------------------------------

    @Test
    fun weakLegacyKeysetsAreRejectedBeforeKeystoreAccess() {
        val root = tempFolder.newFolder("weak_keysets")
        val weak = weakEncryptedKeysetHex()
        val file = writeLegacyXml(root, keysetXml(weak, weak))
        val before = file.readBytes()
        val reader = SecretMigrationBridge.androidLegacyReader(FakeFilesContext(root))

        val error = expectFailure { SecretMigrationBridge.readerReadKnownEntries(reader) }

        assertTrue("weak keysets must be secret container corruption: $error", SecretV2.isCorruption(error))
        assertEquals(SecretFailureKind.CONFIRMED_CORRUPT, SecretFailureClassifier.classify(error))
        assertArrayEquals("weak keyset rejection must not change the XML", before, file.readBytes())
        assertFalse("no backup file may be created", File(file.path + ".bak").exists())
        assertNoSecretMaterial(error.toString())
    }

    @Test
    fun oversizedLegacyXmlIsRejectedAsConfirmedCorruptionWithoutChangingBytes() {
        val root = tempFolder.newFolder("oversized_legacy_xml")
        val keyset = strongEncryptedKeysetHex()
        val padding = "A".repeat(4 * 1024 * 1024 + 64)
        val content = "<map>" +
            "<string name=\"__androidx_security_crypto_encrypted_prefs_key_keyset__\">$keyset</string>" +
            "<string name=\"__androidx_security_crypto_encrypted_prefs_value_keyset__\">$keyset</string>" +
            "<string name=\"padding\">$padding</string>" +
            "</map>"
        val file = writeLegacyXml(root, content)
        val before = file.readBytes()
        assertTrue("fixture must exceed four megabytes", before.size > 4 * 1024 * 1024)
        val reader = SecretMigrationBridge.androidLegacyReader(FakeFilesContext(root))

        val error = expectFailure { SecretMigrationBridge.readerReadKnownEntries(reader) }

        assertTrue("oversized legacy XML must be secret container corruption: $error", SecretV2.isCorruption(error))
        assertEquals(SecretFailureKind.CONFIRMED_CORRUPT, SecretFailureClassifier.classify(error))
        assertArrayEquals("oversized rejection must not change the XML", before, file.readBytes())
        assertFalse("no backup file may be created", File(file.path + ".bak").exists())
        assertNoSecretMaterial(error.toString())
    }

    @Test
    fun legacyXmlSymlinkToValidVictimIsRejectedWithoutChangingVictimOrXml() {
        val root = tempFolder.newFolder("legacy_xml_symlink")
        val keyset = strongEncryptedKeysetHex()
        val victim = File(root, "victim-legacy.xml")
        victim.writeText(keysetXml(keyset, keyset))
        val victimBefore = victim.readBytes()
        val link = legacyXmlPath(root)
        link.parentFile?.mkdirs()
        Files.createSymbolicLink(link.toPath(), victim.toPath())
        val xmlBefore = link.readBytes()
        val reader = SecretMigrationBridge.androidLegacyReader(FakeFilesContext(root))

        val error = expectFailure { SecretMigrationBridge.readerReadKnownEntries(reader) }

        assertTrue("a symlinked legacy XML must be secret container corruption: $error", SecretV2.isCorruption(error))
        assertEquals(SecretFailureKind.CONFIRMED_CORRUPT, SecretFailureClassifier.classify(error))
        assertArrayEquals("the victim file must stay byte-identical", victimBefore, victim.readBytes())
        assertArrayEquals("the symlinked XML bytes must stay unchanged", xmlBefore, link.readBytes())
        assertTrue("the symlink must remain a symlink", Files.isSymbolicLink(link.toPath()))
        assertFalse("no backup file may be created", File(link.path + ".bak").exists())
        assertNoSecretMaterial(error.toString())
    }

    // Regression/characterization: the current JVM parser may already reject these variants
    // through the existing JAXP feature setup; the Android parser compatibility is verified on a
    // device after implementation.
    @Test
    fun doctypeAndEntityLegacyXmlIsRejectedAcrossEncodings() {
        val keyset = strongEncryptedKeysetHex()
        fun document(encoding: String): String =
            "<?xml version=\"1.0\" encoding=\"$encoding\"?>" +
                "<!DOCTYPE map [<!ENTITY padded \"expansion-value\">]>" +
                "<map>" +
                "<string name=\"__androidx_security_crypto_encrypted_prefs_key_keyset__\">$keyset</string>" +
                "<string name=\"__androidx_security_crypto_encrypted_prefs_value_keyset__\">$keyset</string>" +
                "<string name=\"padding\">&padded;</string>" +
                "</map>"
        val variants = listOf(
            "utf8" to document("UTF-8").toByteArray(Charsets.UTF_8),
            "utf16le-bom" to (byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
                document("UTF-16").toByteArray(Charsets.UTF_16LE)),
            "utf16be-bom" to (byteArrayOf(0xFE.toByte(), 0xFF.toByte()) +
                document("UTF-16").toByteArray(Charsets.UTF_16BE)),
            "utf32le-bom" to (byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00, 0x00) +
                document("UTF-32").toByteArray(Charset.forName("UTF-32LE"))),
            "utf32be-bom" to (byteArrayOf(0x00, 0x00, 0xFE.toByte(), 0xFF.toByte()) +
                document("UTF-32").toByteArray(Charset.forName("UTF-32BE")))
        )
        for ((label, bytes) in variants) {
            val root = tempFolder.newFolder("doctype_$label")
            val file = writeLegacyXmlBytes(root, bytes)
            val reader = SecretMigrationBridge.androidLegacyReader(FakeFilesContext(root))

            val error = expectFailure { SecretMigrationBridge.readerReadKnownEntries(reader) }

            assertTrue(
                "$label DOCTYPE/ENTITY must be secret container corruption: $error",
                SecretV2.isCorruption(error)
            )
            assertEquals(SecretFailureKind.CONFIRMED_CORRUPT, SecretFailureClassifier.classify(error))
            assertArrayEquals("$label rejection must not change the XML", bytes, file.readBytes())
            assertFalse("$label must not create a backup file", File(file.path + ".bak").exists())
            assertNoSecretMaterial(error.toString())
        }
    }

    // Regression/characterization: a valid legacy XML must keep passing the precheck and fail
    // later on the missing JVM Android Keystore provider rather than as container corruption.
    @Test
    fun validLegacyKeysetXmlInUtf8AndUtf16PassesPrecheckWithoutChangingBytes() {
        val keyset = strongEncryptedKeysetHex()
        val utf8Document = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>" + keysetXml(keyset, keyset)
        val utf16Document = utf8Document.replace("UTF-8", "UTF-16")
        val variants = listOf(
            "utf8" to utf8Document.toByteArray(Charsets.UTF_8),
            "utf16le-bom" to (byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
                utf16Document.toByteArray(Charsets.UTF_16LE)),
            "utf16be-bom" to (byteArrayOf(0xFE.toByte(), 0xFF.toByte()) +
                utf16Document.toByteArray(Charsets.UTF_16BE))
        )
        for ((label, bytes) in variants) {
            val root = tempFolder.newFolder("valid_xml_$label")
            val file = writeLegacyXmlBytes(root, bytes)
            val reader = SecretMigrationBridge.androidLegacyReader(FakeFilesContext(root))

            assertTrue("reader.exists() must see $label", SecretMigrationBridge.readerExists(reader))
            val error = expectFailure { SecretMigrationBridge.readerReadKnownEntries(reader) }

            assertFalse("$label precheck must accept valid XML: $error", SecretV2.isCorruption(error))
            assertNotEquals(
                "$label precheck must reach the missing Android Keystore on the JVM",
                SecretFailureKind.CONFIRMED_CORRUPT,
                SecretFailureClassifier.classify(error)
            )
            assertArrayEquals("$label XML bytes must stay unchanged", bytes, file.readBytes())
            assertFalse("$label must not create a backup file", File(file.path + ".bak").exists())
            assertNoSecretMaterial(error.toString())
        }
    }

    @Test
    fun residualLegacyCleanupStillRunsWhenMigrationMarkerReadFails() {
        val h = Harness(legacyExists = false)
        h.reader.existsResult = false
        h.reader.artifactsOverride = true
        h.reader.readFailure = AssertionError("legacy entries must not be read for residual cleanup")
        h.destroyer.result = { ContainerDestruction(filesGone = true, keyDeleted = true) }
        h.general.getBooleanThrows = { it == h.markerKey }

        val result = h.migrate()

        assertEquals("TRANSIENT_FAILURE", SecretMigrationBridge.statusName(result))
        assertEquals("the unreadable legacy residue is still destroyed", 1, h.destroyer.calls)
        val cleanup = SecretMigrationBridge.legacyCleanup(result)
        assertNotNull("the cleanup outcome must be reported", cleanup)
        assertTrue("the cleanup outcome must say the key was deleted", cleanup!!.keyDeleted)
        assertFalse(SecretMigrationBridge.legacyCleanupPending(result))
        assertEquals("no legacy entry may be read", 0, h.reader.readCalls)
        assertEquals(0, h.target.writeCalls)
        assertFalse(h.general.getBoolean(h.cleanupKey, false))
        assertTrue(
            "a failed marker read must not write the verified marker",
            h.events.none { it.startsWith("durable:${h.markerKey}") }
        )
        assertSanitized(result)
        assertSanitizedMessages(h)
    }

    @Test
    fun legacyArtifactProbeFailureWithoutMainXmlIsTransientAndSkipsCleanup() {
        val h = Harness(legacyExists = false)
        val reader = SecretMigrationBridge.legacyReaderProxy(
            exists = { false },
            readKnownEntries = { throw AssertionError("legacy entries must not be read") },
            artifactsPresent = { throw ProviderException("legacy artifact probe failed") }
        )

        val result = h.migrate(readerProxy = reader)

        assertEquals("TRANSIENT_FAILURE", SecretMigrationBridge.statusName(result))
        assertEquals(0, h.destroyer.calls)
        assertEquals(0, h.reader.readCalls)
        assertEquals(0, h.target.writeCalls)
        assertFalse(h.general.getBoolean(h.cleanupKey, false))
        assertSanitized(result)
        assertSanitizedMessages(h)
    }

    // ---------------------------------------------------------------------------------------
    // (f) Unverified migration rebuild of a corrupt or key-less existing target
    // ---------------------------------------------------------------------------------------

    @Test
    fun unverifiedMigrationRebuildsExistingTargetWhoseGenerationKeyIsMissing() {
        val dir = tempFolder.newFolder("rebuild_missing_generation_key")
        val file = newSecretContainerFile(dir)
        val foreignKey = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val stale: Map<String, SecretEntry> = mapOf(
            "zotero_api_key" to SecretEntry.Text("stale-gen1-value")
        )
        file.writeBytes(SecretContainerFormat.sealVersioned(stale, foreignKey, 1, epoch = 5L))
        val key = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        var loadOrCreateCalls = 0
        val provider = SecretV2.keyProvider(
            loadOrCreateKey = {
                loadOrCreateCalls++
                key
            },
            deleteKey = { false },
            containsKey = { false },
            hardwareStatus = { SecretV2.hardwareStatus(true, false) },
            loadExistingKey = { null }
        ) as SecretKeyProvider
        val storage = CountingStorage(AtomicFileContainerStorage(file))
        val target = KeystoreSecretMigrationTarget(storage, provider)
        val harness = Harness(targetPresent = true)

        val result = harness.migrate(targetProxy = target)

        assertEquals("MIGRATED", SecretMigrationBridge.statusName(result))
        assertEquals(
            "a target whose generation key is gone must be deleted once before rebuilding",
            1,
            storage.deleteCount
        )
        assertEquals(
            "the rebuilt generation-0 target must be written exactly once",
            1,
            storage.writeCount
        )
        assertEquals(fullEntries().size, SecretMigrationBridge.migratedEntryCount(result))
        assertEquals("legacy cleanup runs once after verification", 1, harness.destroyer.calls)
        assertTrue(
            "the verified marker is durable true",
            harness.general.getBoolean(harness.markerKey, false)
        )
        assertTrue("the rebuilt target exists", target.exists())
        assertEquals(
            "the rebuilt target is a fresh generation-0 container",
            0,
            SecretContainerFormat.inspectHeader(file.readBytes()).generation
        )
        assertEquals(
            "every legacy entry is readable from the rebuilt target",
            fullEntries(),
            target.readAllEntries()
        )
        assertEquals(
            "the missing generation key is replaced by one generation-0 creation",
            1,
            loadOrCreateCalls
        )
        assertFalse(
            "no new-container wipe record is left behind",
            harness.general.getBoolean(harness.newKey, false)
        )
        assertFalse(
            "legacy cleanup finished",
            SecretMigrationBridge.legacyCleanupPending(result)
        )
        assertSanitized(result)
        assertSanitizedMessages(harness)
    }

    @Test
    fun unverifiedMigrationExplicitlyDeletesAndRebuildsCorruptHeaderTarget() {
        val dir = tempFolder.newFolder("rebuild_corrupt_header_target")
        val file = newSecretContainerFile(dir)
        val corruptBytes = "not-a-zrs2-container".toByteArray() + ByteArray(64)
        file.writeBytes(corruptBytes)
        val key = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        var loadOrCreateCalls = 0
        val provider = SecretV2.keyProvider(
            loadOrCreateKey = {
                loadOrCreateCalls++
                key
            },
            deleteKey = { false },
            containsKey = { false },
            hardwareStatus = { SecretV2.hardwareStatus(true, false) },
            loadExistingKey = { key }
        ) as SecretKeyProvider
        val storage = CountingStorage(AtomicFileContainerStorage(file))
        val target = KeystoreSecretMigrationTarget(storage, provider)
        val harness = Harness(targetPresent = true)

        val result = harness.migrate(targetProxy = target)

        assertEquals("MIGRATED", SecretMigrationBridge.statusName(result))
        assertEquals(
            "a corrupt target must be explicitly deleted once before rebuilding",
            1,
            storage.deleteCount
        )
        assertEquals(
            "the rebuilt generation-0 target must be written exactly once",
            1,
            storage.writeCount
        )
        assertEquals(fullEntries(), target.readAllEntries())
        assertEquals(
            "the rebuilt target is a fresh generation-0 container",
            0,
            SecretContainerFormat.inspectHeader(file.readBytes()).generation
        )
        assertEquals("legacy cleanup runs once after verification", 1, harness.destroyer.calls)
        assertTrue(
            "the verified marker is durable true",
            harness.general.getBoolean(harness.markerKey, false)
        )
        assertEquals(1, loadOrCreateCalls)
        assertSanitized(result)
        assertSanitizedMessages(harness)
    }

    @Test
    fun unverifiedMigrationKeepsLegacyWhenDeletingCorruptTargetFails() {
        val dir = tempFolder.newFolder("refusing_delete_corrupt_target")
        val file = newSecretContainerFile(dir)
        val corruptBytes = "not-a-zrs2-container".toByteArray() + ByteArray(64)
        file.writeBytes(corruptBytes)
        val key = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        var loadOrCreateCalls = 0
        val provider = SecretV2.keyProvider(
            loadOrCreateKey = {
                loadOrCreateCalls++
                key
            },
            deleteKey = { false },
            containsKey = { false },
            hardwareStatus = { SecretV2.hardwareStatus(true, false) },
            loadExistingKey = { key }
        ) as SecretKeyProvider
        val storage = RefusingDeleteStorage(AtomicFileContainerStorage(file))
        val target = KeystoreSecretMigrationTarget(storage, provider)
        val harness = Harness(targetPresent = true)

        val result = harness.migrate(targetProxy = target)

        assertEquals(
            "a refused deletion keeps the migration from being reported as complete",
            "NEW_CONTAINER_CORRUPT",
            SecretMigrationBridge.statusName(result)
        )
        assertFalse(
            "a refused deletion is an unsuccessful rollback",
            SecretMigrationBridge.rollbackSucceeded(result)
        )
        assertEquals(
            "legacy must not be cleaned when the corrupt target could not be deleted",
            0,
            harness.destroyer.calls
        )
        assertFalse(
            "the verified marker must stay false",
            harness.general.getBoolean(harness.markerKey, false)
        )
        assertTrue(
            "the corrupt target bytes must stay untouched",
            file.readBytes().contentEquals(corruptBytes)
        )
        assertEquals(
            "the rebuild attempts to delete the corrupt target once",
            1,
            storage.deleteCount
        )
        assertEquals(
            "no key may be created when the corrupt target could not be deleted",
            0,
            loadOrCreateCalls
        )
        assertTrue("the legacy container stays readable", harness.reader.existsResult)
        assertEquals("the legacy entries stay intact", fullEntries(), harness.reader.entries)
        val errorType = SecretMigrationBridge.errorType(result)
        assertNotNull("the failure must report a sanitized error type", errorType)
        assertTrue("the error type must not be blank", !errorType.isNullOrBlank())
        assertSanitized(result)
        assertSanitizedMessages(harness)

        // R2-P111-F4: deleting the corrupt target succeeds, but the rebuilding write still fails.
        // The rollback itself is complete, so it must report success while the retry error decides
        // the status and errorType and the legacy container stays as the only complete copy.
        val retryDir = tempFolder.newFolder("rebuild_retry_failure")
        val retryFile = newSecretContainerFile(retryDir)
        retryFile.writeBytes(corruptBytes)
        val retryFailure = ureFailure(
            "Failed to obtain information about key",
            KeyStoreException("Keystore service is busy")
        )
        var retryLoadOrCreateCalls = 0
        val retryProvider = object : SecretKeyProvider {
            override fun loadOrCreateKey(): javax.crypto.SecretKey {
                retryLoadOrCreateCalls++
                throw retryFailure
            }

            override fun loadExistingKey(): javax.crypto.SecretKey? = null

            override fun deleteKey(): Boolean = false

            override fun containsKey(): Boolean = false

            override fun hardwareStatus(): SecretKeyHardwareStatus =
                SecretKeyHardwareStatus(true, false)
        }
        val retryStorage = CountingStorage(AtomicFileContainerStorage(retryFile))
        val retryTarget = KeystoreSecretMigrationTarget(retryStorage, retryProvider)
        val retryHarness = Harness(targetPresent = true)

        val retryResult = retryHarness.migrate(targetProxy = retryTarget)

        assertEquals(
            "a transient rebuild failure keeps the transient status",
            "TRANSIENT_FAILURE",
            SecretMigrationBridge.statusName(retryResult)
        )
        assertTrue(
            "the corrupt target was deleted, so the rollback itself succeeded",
            SecretMigrationBridge.rollbackSucceeded(retryResult)
        )
        assertEquals(
            "the damaged target is deleted once before the rebuild is retried",
            1,
            retryStorage.deleteCount
        )
        assertEquals(
            "nothing is written when the rebuilding key cannot be loaded",
            0,
            retryStorage.writeCount
        )
        assertEquals("the rebuild tries one generation-0 key load", 1, retryLoadOrCreateCalls)
        assertEquals(
            "the error type comes from the transient retry failure",
            "UnrecoverableKeyException",
            SecretMigrationBridge.errorType(retryResult)
        )
        assertEquals(
            "legacy must not be cleaned when rebuilding fails",
            0,
            retryHarness.destroyer.calls
        )
        assertFalse(
            "the verified marker must stay false",
            retryHarness.general.getBoolean(retryHarness.markerKey, false)
        )
        assertTrue("the legacy container stays readable", retryHarness.reader.existsResult)
        assertEquals("the legacy entries stay intact", fullEntries(), retryHarness.reader.entries)
        assertFalse("the deleted corrupt target is gone", retryFile.exists())
        assertSanitized(retryResult)
        assertSanitizedMessages(retryHarness)
    }

    @Test
    fun readbackFailureDoesNotTriggerCorruptTargetRebuild() {
        val dir = tempFolder.newFolder("readback_failure_no_rebuild")
        val file = newSecretContainerFile(dir)
        val key = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        var loadOrCreateCalls = 0
        val provider = SecretV2.keyProvider(
            loadOrCreateKey = {
                loadOrCreateCalls++
                key
            },
            deleteKey = { false },
            containsKey = { false },
            hardwareStatus = { SecretV2.hardwareStatus(true, false) },
            loadExistingKey = { key }
        ) as SecretKeyProvider
        val storage = CorruptAfterWriteStorage(AtomicFileContainerStorage(file))
        val target = KeystoreSecretMigrationTarget(storage, provider)
        val harness = Harness(targetPresent = false)

        val result = harness.migrate(targetProxy = target)

        assertEquals(
            "a failed readback after a successful write is a verification failure",
            "VERIFICATION_FAILED",
            SecretMigrationBridge.statusName(result)
        )
        assertTrue(
            "the unverified target is rolled back after the failed readback",
            SecretMigrationBridge.rollbackSucceeded(result)
        )
        assertEquals(
            "the initial write happens exactly once",
            1,
            storage.writeCount
        )
        assertEquals(
            "the failed readback rolls the target back once and never rebuilds it",
            1,
            storage.deleteCount
        )
        assertEquals(
            "legacy must not be cleaned after a failed verification",
            0,
            harness.destroyer.calls
        )
        assertFalse(
            "the verified marker must stay false",
            harness.general.getBoolean(harness.markerKey, false)
        )
        assertEquals(
            "the generation-0 key is created once for the initial write",
            1,
            loadOrCreateCalls
        )
        assertSanitized(result)
        assertSanitizedMessages(harness)
    }

    @Test
    fun readbackFailureWithPreexistingTarget_rollsBackWithoutCorruptTargetRebuild() {
        val dir = tempFolder.newFolder("readback_failure_with_existing_target")
        val file = newSecretContainerFile(dir)
        val existingKey = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val replacementKey = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val existing: Map<String, SecretEntry> = mapOf(
            "zotero_api_key" to SecretEntry.Text("old-target-value")
        )
        file.writeBytes(SecretContainerFormat.sealVersioned(existing, existingKey, 0, epoch = 1L))
        var loadOrCreateCalls = 0
        val provider = object : SecretKeyProvider {
            override fun loadOrCreateKey(): javax.crypto.SecretKey {
                loadOrCreateCalls++
                return replacementKey
            }

            override fun loadExistingKey(): javax.crypto.SecretKey = existingKey

            override fun deleteKey(): Boolean = false

            override fun containsKey(): Boolean = false

            override fun hardwareStatus(): SecretKeyHardwareStatus =
                SecretKeyHardwareStatus(true, false)
        }
        val storage = CorruptAfterWriteStorage(AtomicFileContainerStorage(file))
        val target = KeystoreSecretMigrationTarget(storage, provider)
        val harness = Harness(targetPresent = true)

        val result = harness.migrate(targetProxy = target)

        assertEquals(
            "a readback failure with a preexisting target is still a verification failure, not a corrupt-target rebuild",
            "VERIFICATION_FAILED",
            SecretMigrationBridge.statusName(result)
        )
        assertTrue(
            "the unverified target is rolled back after the failed readback",
            SecretMigrationBridge.rollbackSucceeded(result)
        )
        assertEquals(
            "the initial write happens exactly once and the failed readback never retries a rebuild",
            1,
            storage.writeCount
        )
        assertEquals(
            "the failed readback rolls the target back once and never deletes it twice for a rebuild",
            1,
            storage.deleteCount
        )
        assertEquals(
            "a readback failure must not create or reuse a replacement generation key",
            0,
            loadOrCreateCalls
        )
        assertEquals(
            "legacy must not be cleaned after a failed verification",
            0,
            harness.destroyer.calls
        )
        assertFalse(
            "the verified marker must stay false",
            harness.general.getBoolean(harness.markerKey, false)
        )
        assertFalse(
            "the rolled-back container file is gone",
            file.exists()
        )
        assertTrue("the legacy container stays readable", harness.reader.existsResult)
        assertEquals("the legacy entries stay intact", fullEntries(), harness.reader.entries)
        assertSanitized(result)
        assertSanitizedMessages(harness)
    }

    @Test
    fun unverifiedMigrationRebuildRetryWithConfirmedCorruptKeyReportsNewContainerCorrupt() {
        val dir = tempFolder.newFolder("rebuild_retry_confirmed_corrupt")
        val file = newSecretContainerFile(dir)
        file.writeBytes("not-a-zrs2-container".toByteArray() + ByteArray(64))
        var loadOrCreateCalls = 0
        val provider = object : SecretKeyProvider {
            override fun loadOrCreateKey(): javax.crypto.SecretKey {
                loadOrCreateCalls++
                throw SecretKeyPermanentlyUnusableException(SecretFailureMessages.MASTER_KEY_NOT_AES)
            }

            override fun loadExistingKey(): javax.crypto.SecretKey? = null

            override fun deleteKey(): Boolean = false

            override fun containsKey(): Boolean = false

            override fun hardwareStatus(): SecretKeyHardwareStatus =
                SecretKeyHardwareStatus(true, false)
        }
        val storage = CountingStorage(AtomicFileContainerStorage(file))
        val target = KeystoreSecretMigrationTarget(storage, provider)
        val harness = Harness(targetPresent = true)

        val result = harness.migrate(targetProxy = target)

        assertEquals(
            "a confirmed-corrupt rebuild failure must report the new container as corrupt",
            "NEW_CONTAINER_CORRUPT",
            SecretMigrationBridge.statusName(result)
        )
        assertTrue(
            "the damaged target was deleted, so the rollback itself succeeded",
            SecretMigrationBridge.rollbackSucceeded(result)
        )
        assertEquals(
            "the damaged target is deleted once before the rebuild is retried",
            1,
            storage.deleteCount
        )
        assertEquals(
            "nothing is written when the rebuilding key is permanently unusable",
            0,
            storage.writeCount
        )
        assertEquals("the rebuild tries one generation-0 key load", 1, loadOrCreateCalls)
        assertEquals(
            "the error type comes from the permanent-unusable retry failure",
            "UnrecoverableKeyException",
            SecretMigrationBridge.errorType(result)
        )
        assertEquals(
            "legacy must not be cleaned when rebuilding fails",
            0,
            harness.destroyer.calls
        )
        assertFalse(
            "the verified marker must stay false",
            harness.general.getBoolean(harness.markerKey, false)
        )
        assertTrue("the legacy container stays readable", harness.reader.existsResult)
        assertEquals("the legacy entries stay intact", fullEntries(), harness.reader.entries)
        assertFalse("the deleted corrupt target is gone", file.exists())
        assertSanitized(result)
        assertSanitizedMessages(harness)
    }
}
