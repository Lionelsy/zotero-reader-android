package io.github.lionelsy.zoteroreader.data.prefs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.UnrecoverableKeyException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * JVM behaviour of the migration target's read path: inspecting or reading an existing new
 * container must load the existing master key only, never create an alias as a side effect.
 * A missing key alias is reported as [UnrecoverableKeyException] (confirmed corruption), and an
 * existing alias reads the container normally.
 */
class SecretMigrationTargetTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun newAesKey(): SecretKey =
        KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private class FakeKeyProvider(
        private val realKey: SecretKey,
        private val decoyKey: SecretKey,
        var keyPresent: Boolean
    ) {
        var loadOrCreateCalls: Int = 0
        var deleteCalls: Int = 0

        val proxy: SecretKeyProvider = SecretV2.keyProvider(
            loadOrCreateKey = {
                loadOrCreateCalls++
                decoyKey
            },
            deleteKey = {
                deleteCalls++
                keyPresent = false
                true
            },
            containsKey = { keyPresent },
            hardwareStatus = { SecretV2.hardwareStatus(true, false) },
            loadExistingKey = { if (keyPresent) realKey else null }
        ) as SecretKeyProvider
    }

    @Test
    fun readingExistingTargetWithMissingKeyAliasFailsUnrecoverableWithoutCreatingAlias() {
        val dir = tempFolder.newFolder("missing_key_target")
        val file = newSecretContainerFile(dir)
        val realKey = newAesKey()
        val decoyKey = newAesKey()
        val entries: Map<String, SecretEntry> = mapOf(
            "zotero_api_key" to SecretEntry.Text("existing-secret-value")
        )
        file.writeBytes(SecretContainerFormat.sealVersioned(entries, realKey, 0, epoch = 1L))
        val provider = FakeKeyProvider(realKey, decoyKey, keyPresent = false)
        val target = KeystoreSecretMigrationTarget(AtomicFileContainerStorage(file), provider.proxy)

        assertTrue("the target file exists", target.exists())
        assertEquals("exists() must not load or create the master key", 0, provider.loadOrCreateCalls)

        val error = try {
            target.readAllEntries()
            throw AssertionError("Expected an exception")
        } catch (e: Throwable) {
            e
        }

        assertTrue(
            "a missing master key must surface UnrecoverableKeyException: $error",
            error is UnrecoverableKeyException
        )
        assertEquals(SecretFailureKind.CONFIRMED_CORRUPT, SecretFailureClassifier.classify(error))
        assertEquals("reading an existing target must not create an alias", 0, provider.loadOrCreateCalls)
        assertEquals("no key alias may be deleted on a read", 0, provider.deleteCalls)
        assertFalse("the failure must not leak a credential key name", error.toString().contains("zotero_api_key"))
        assertFalse("the failure must not leak a credential value", error.toString().contains("existing-secret-value"))
    }

    @Test
    fun readingExistingTargetWithPresentKeyReturnsEntriesWithoutCreatingAlias() {
        val dir = tempFolder.newFolder("present_key_target")
        val file = newSecretContainerFile(dir)
        val realKey = newAesKey()
        val decoyKey = newAesKey()
        val entries: Map<String, SecretEntry> = mapOf(
            "zotero_api_key" to SecretEntry.Text("existing-secret-value"),
            "onedrive_token_expires_at" to SecretEntry.Number(42L)
        )
        file.writeBytes(SecretContainerFormat.sealVersioned(entries, realKey, 0, epoch = 1L))
        val provider = FakeKeyProvider(realKey, decoyKey, keyPresent = true)
        val target = KeystoreSecretMigrationTarget(AtomicFileContainerStorage(file), provider.proxy)

        assertTrue("the target file exists", target.exists())
        assertEquals(0, provider.loadOrCreateCalls)
        assertEquals("the existing key must read the container", entries, target.readAllEntries())
        assertEquals("an existing alias must not trigger key creation", 0, provider.loadOrCreateCalls)
    }

    @Test
    fun targetExistsTreatsStatErrorAsPresentWithoutLoadingOrCreatingKey() {
        val dir = tempFolder.newFolder("target_probe_error")
        val blocker = File(dir, "blocker").apply { writeText("not a directory") }
        val blockedContainer = File(blocker, NEW_SECRET_CONTAINER_FILE_NAME)
        assertFalse(
            "precondition: Files.exists hides the stat error as absent",
            Files.exists(blockedContainer.toPath(), LinkOption.NOFOLLOW_LINKS)
        )
        val provider = FakeKeyProvider(newAesKey(), newAesKey(), keyPresent = false)
        val target = KeystoreSecretMigrationTarget(
            AtomicFileContainerStorage(blockedContainer),
            provider.proxy
        )

        assertTrue("a target stat error must be treated as present", target.exists())
        assertEquals("probing must not load or create a key", 0, provider.loadOrCreateCalls)

        val error = try {
            target.readAllEntries()
            throw AssertionError("Expected an exception")
        } catch (e: Throwable) {
            e
        }
        assertTrue("a stat error on read must be transient: $error", error is IOException)
        assertEquals(SecretFailureKind.POSSIBLY_TRANSIENT, SecretFailureClassifier.classify(error))
        assertEquals("reading must not create a missing key", 0, provider.loadOrCreateCalls)
    }

    @Test
    fun migrationTargetWritesVersionedContainerWithGenerationAndEpoch() {
        val dir = tempFolder.newFolder("write_target")
        val file = newSecretContainerFile(dir)
        val realKey = newAesKey()
        val entries: Map<String, SecretEntry> = mapOf(
            "zotero_api_key" to SecretEntry.Text("migrated-secret-value")
        )
        val provider = FakeKeyProvider(realKey, realKey, keyPresent = true)
        val target = KeystoreSecretMigrationTarget(AtomicFileContainerStorage(file), provider.proxy)

        target.writeEntriesAtomically(entries)

        val bytes = file.readBytes()
        val header = SecretContainerFormat.inspectHeader(bytes)
        assertTrue("migration must write the versioned store format", header.versioned)
        assertEquals(0, header.generation)
        assertTrue("migration must record a positive write epoch", header.epoch >= 1L)
        assertEquals(entries, SecretContainerFormat.openVersioned(bytes, realKey))
    }
}
