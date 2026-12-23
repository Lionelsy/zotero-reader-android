package io.github.lionelsy.zoteroreader.data.prefs

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.Provider
import java.security.ProviderException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Behaviour of the production legacy-container detection and destruction helpers over the
 * scripted `AndroidKeyStore` and a fake files context: the legacy alias must be probed directly
 * through `getKey` (never `containsAlias`), a throwing probe counts conservatively as present,
 * and destroying the legacy container proves alias deletion with the API-level aware rule.
 */
class LegacyAliasDetectionHardeningTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val oldAlias: String = SecretV2.OLD_MASTER_KEY_ALIAS
    private lateinit var scriptedProvider: Provider

    @Before
    fun installScriptedKeyStore() {
        ScriptedAndroidKeyStore.reset()
        scriptedProvider = ScriptedAndroidKeyStore.register()
        SafeCrashRecorder.clearRecentNonFatalsForTest()
    }

    @After
    fun removeScriptedKeyStore() {
        ScriptedAndroidKeyStore.unregister(scriptedProvider)
        ScriptedAndroidKeyStore.reset()
        SafeCrashRecorder.clearRecentNonFatalsForTest()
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

    private fun legacyXmlFile(root: File): File =
        File(root, "shared_prefs/${AppPreferences.SECRET_PREFS_NAME}.xml")

    private fun legacyBackupFile(root: File): File =
        File(legacyXmlFile(root).path + ".bak")

    private fun writeFile(file: File, content: String) {
        file.parentFile?.mkdirs()
        file.writeText(content)
    }

    private fun newAesKey(): SecretKey =
        KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Test
    fun legacyAliasPresentUsesGetKeyAndTreatsContainsAliasFalseNegativeAsPresent() {
        val root = tempFolder.newFolder("h1_false_negative")
        val context = FakeFilesContext(root)
        ScriptedAndroidKeyStore.addKey(oldAlias, newAesKey())
        writeFile(legacyXmlFile(root), "<map/>")
        ScriptedAndroidKeyStore.containsAliasOverrides[oldAlias] = false

        assertTrue(
            "an XML with a getKey-visible legacy alias must be reported readable even when " +
                "containsAlias lies",
            legacySecretReadableContainerPresent(context)
        )
        assertTrue("the legacy XML must exist before deletion", legacyXmlFile(root).delete())
        assertTrue(
            "the surviving legacy alias is still an artifact even without XML files",
            legacySecretArtifactsPresent(context)
        )
        assertFalse(
            "without a legacy container file the container is not readable",
            legacySecretReadableContainerPresent(context)
        )
        assertTrue(
            "legacy detection must not call containsAlias",
            ScriptedAndroidKeyStore.containsAliasCalls.isEmpty()
        )
        assertTrue(
            "the legacy alias must be probed through getKey",
            ScriptedAndroidKeyStore.getKeyCalls.contains(oldAlias)
        )
    }

    @Test
    fun legacyAliasPresentTreatsGetKeyFailureAsPresent() {
        val root = tempFolder.newFolder("h2_getkey_failure")
        val context = FakeFilesContext(root)
        ScriptedAndroidKeyStore.addAliasOnly(oldAlias)
        ScriptedAndroidKeyStore.containsAliasOverrides[oldAlias] = false
        ScriptedAndroidKeyStore.getKeyFailure = ProviderException("busy")
        ScriptedAndroidKeyStore.getKeyFailuresRemaining = -1

        assertTrue(
            "a getKey failure must conservatively count the legacy alias as an artifact",
            legacySecretArtifactsPresent(context)
        )
        writeFile(legacyXmlFile(root), "<map/>")
        assertTrue(
            "a getKey failure with a legacy XML must conservatively report a readable container",
            legacySecretReadableContainerPresent(context)
        )
        assertTrue(
            "legacy detection must not call containsAlias",
            ScriptedAndroidKeyStore.containsAliasCalls.isEmpty()
        )
    }

    @Test
    fun legacyAliasPresentReturnsFalseWhenGetKeyIsNullEvenIfContainsAliasTrue() {
        val root = tempFolder.newFolder("h3_false_positive")
        val context = FakeFilesContext(root)
        ScriptedAndroidKeyStore.containsAliasOverrides[oldAlias] = true

        assertFalse(
            "no files and a null getKey must not report artifacts",
            legacySecretArtifactsPresent(context)
        )
        assertFalse(
            "no files and a null getKey must not report a readable container",
            legacySecretReadableContainerPresent(context)
        )

        writeFile(legacyXmlFile(root), "<map/>")
        assertTrue("the legacy XML itself is an artifact", legacySecretArtifactsPresent(context))
        assertFalse(
            "a containsAlias false positive with a null getKey must not report a readable container",
            legacySecretReadableContainerPresent(context)
        )
        assertTrue(
            "legacy detection must not call containsAlias",
            ScriptedAndroidKeyStore.containsAliasCalls.isEmpty()
        )
    }

    @Test
    fun destroyLegacySecretContainerDeletesAliasDirectlyWhenContainsAliasFalseNegative() {
        val root = tempFolder.newFolder("h4_false_negative_destroy")
        val context = FakeFilesContext(root)
        writeFile(legacyXmlFile(root), "<map/>")
        ScriptedAndroidKeyStore.addKey(oldAlias, newAesKey())
        ScriptedAndroidKeyStore.containsAliasOverrides[oldAlias] = false

        val destruction = destroyLegacySecretContainer(context)

        assertTrue("the legacy container files must be deleted", destruction.filesGone)
        assertTrue("the legacy alias must be proven deleted", destruction.keyDeleted)
        assertEquals(
            "the legacy alias must be deleted directly without containsAlias",
            listOf(oldAlias),
            ScriptedAndroidKeyStore.deleteEntryCalls
        )
        assertNull(
            "the legacy alias must actually be removed from the keystore",
            ScriptedAndroidKeyStore.keys[oldAlias]
        )
        assertEquals(
            "the alias must be verified through getKey",
            listOf(oldAlias),
            ScriptedAndroidKeyStore.getKeyCalls
        )
        assertTrue(
            "legacy destruction must not call containsAlias",
            ScriptedAndroidKeyStore.containsAliasCalls.isEmpty()
        )
        assertFalse("the legacy XML must be gone", legacyXmlFile(root).exists())
        assertFalse("the legacy backup XML must be gone", legacyBackupFile(root).exists())
    }

    @Test
    fun destroyLegacySecretContainerDoesNotClaimDeletedWhenDeleteThrowsAndGetKeyNullOnPre31() {
        val root = tempFolder.newFolder("h5_delete_throws_pre31")
        val context = FakeFilesContext(root)
        writeFile(legacyXmlFile(root), "<map/>")
        ScriptedAndroidKeyStore.containsAliasOverrides[oldAlias] = false
        ScriptedAndroidKeyStore.deleteEntryFailure = ProviderException("delete failed")
        ScriptedAndroidKeyStore.deleteEntryFailuresRemaining = -1

        val destruction = destroyLegacySecretContainer(context)

        assertTrue("the legacy container files must be deleted", destruction.filesGone)
        assertFalse(
            "a throwing deleteEntry with a null getKey check must not claim the alias is deleted " +
                "on API <= 30",
            destruction.keyDeleted
        )
        assertEquals(
            "the legacy alias deleteEntry must still be attempted",
            listOf(oldAlias),
            ScriptedAndroidKeyStore.deleteEntryCalls
        )
        assertEquals(
            "the legacy alias must be verified through getKey",
            listOf(oldAlias),
            ScriptedAndroidKeyStore.getKeyCalls
        )
        assertTrue(
            "legacy destruction must not call containsAlias",
            ScriptedAndroidKeyStore.containsAliasCalls.isEmpty()
        )
    }

    @Test
    fun destroyLegacySecretContainerAtSdk31ProvesDeletionFromNullGetKeyEvenWhenDeleteThrows() {
        // Segment 1: at API 31+ a throwing deleteEntry followed by a null getKey proves deletion.
        val firstRoot = tempFolder.newFolder("h6_sdk31_delete_throws")
        val firstContext = FakeFilesContext(firstRoot)
        writeFile(legacyXmlFile(firstRoot), "<map/>")
        ScriptedAndroidKeyStore.deleteEntryFailure = ProviderException("delete failed")
        ScriptedAndroidKeyStore.deleteEntryFailuresRemaining = -1

        val first = SecretMigrationBridge.destroyLegacySecretContainer(firstContext, 31)

        assertTrue("API 31+ with getKey null after a throwing deleteEntry proves deletion", first.keyDeleted)
        assertTrue("the legacy container files must be deleted", first.filesGone)
        assertEquals(listOf(oldAlias), ScriptedAndroidKeyStore.deleteEntryCalls)
        assertEquals(listOf(oldAlias), ScriptedAndroidKeyStore.getKeyCalls)

        // Segment 2: even at API 31+, a getKey that still returns a key never proves deletion.
        ScriptedAndroidKeyStore.reset()
        val secondRoot = tempFolder.newFolder("h6_sdk31_key_survives")
        val secondContext = FakeFilesContext(secondRoot)
        writeFile(legacyXmlFile(secondRoot), "<map/>")
        val aes = newAesKey()
        ScriptedAndroidKeyStore.addKey(oldAlias, aes)
        ScriptedAndroidKeyStore.deleteEntryRemovesKey = false

        val second = SecretMigrationBridge.destroyLegacySecretContainer(secondContext, 31)

        assertFalse("a getKey that still returns a key never proves deletion", second.keyDeleted)
        assertSame(
            "the surviving legacy alias must keep its key object",
            aes,
            ScriptedAndroidKeyStore.keys[oldAlias]
        )
        assertEquals(listOf(oldAlias), ScriptedAndroidKeyStore.deleteEntryCalls)
    }

    @Test
    fun destroyLegacySecretContainerKeepsKeyDeletedFalseWhenGetKeyStillReturnsKey() {
        val root = tempFolder.newFolder("h7_key_survives")
        val context = FakeFilesContext(root)
        writeFile(legacyXmlFile(root), "<map/>")
        val aes = newAesKey()
        ScriptedAndroidKeyStore.addKey(oldAlias, aes)
        ScriptedAndroidKeyStore.deleteEntryRemovesKey = false

        val destruction = destroyLegacySecretContainer(context)

        assertFalse("a getKey that still returns a key never proves deletion", destruction.keyDeleted)
        assertEquals(listOf(oldAlias), ScriptedAndroidKeyStore.deleteEntryCalls)
        assertSame(
            "the surviving legacy alias must keep its key object",
            aes,
            ScriptedAndroidKeyStore.keys[oldAlias]
        )
    }

    @Test
    fun destroyLegacySecretContainerKeepsKeyDeletedFalseWhenGetKeyThrows() {
        val root = tempFolder.newFolder("h8_getkey_throws")
        val context = FakeFilesContext(root)
        writeFile(legacyXmlFile(root), "<map/>")
        ScriptedAndroidKeyStore.addKey(oldAlias, newAesKey())
        ScriptedAndroidKeyStore.getKeyThrowsWhenAliasAbsent = true
        ScriptedAndroidKeyStore.getKeyFailure = ProviderException("check failed")
        ScriptedAndroidKeyStore.getKeyFailuresRemaining = -1
        ScriptedAndroidKeyStore.deleteEntryRemovesKey = true

        val destruction = destroyLegacySecretContainer(context)

        assertFalse(
            "a throwing getKey check must not claim the legacy alias is deleted",
            destruction.keyDeleted
        )
        assertTrue("the legacy container files must be deleted", destruction.filesGone)
        assertEquals(listOf(oldAlias), ScriptedAndroidKeyStore.deleteEntryCalls)
        assertTrue("the legacy key entry must be removed by deleteEntry", ScriptedAndroidKeyStore.keys.isEmpty())
        assertTrue(
            "legacy destruction must not call containsAlias",
            ScriptedAndroidKeyStore.containsAliasCalls.isEmpty()
        )
    }

    @Test
    fun destroyLegacySecretContainerSdkMatrixForIsAliasDeletionProven() {
        val firstRoot = tempFolder.newFolder("h9_sdk30")
        val firstContext = FakeFilesContext(firstRoot)
        writeFile(legacyXmlFile(firstRoot), "<map/>")
        ScriptedAndroidKeyStore.deleteEntryFailure = ProviderException("delete failed")
        ScriptedAndroidKeyStore.deleteEntryFailuresRemaining = -1

        val at30 = SecretMigrationBridge.destroyLegacySecretContainer(firstContext, 30)

        assertFalse(
            "API 30 cannot prove deletion when deleteEntry throws and getKey is null",
            at30.keyDeleted
        )
        assertEquals(listOf(oldAlias), ScriptedAndroidKeyStore.deleteEntryCalls)

        ScriptedAndroidKeyStore.reset()
        val secondRoot = tempFolder.newFolder("h9_sdk31")
        val secondContext = FakeFilesContext(secondRoot)
        writeFile(legacyXmlFile(secondRoot), "<map/>")
        ScriptedAndroidKeyStore.deleteEntryFailure = ProviderException("delete failed")
        ScriptedAndroidKeyStore.deleteEntryFailuresRemaining = -1

        val at31 = SecretMigrationBridge.destroyLegacySecretContainer(secondContext, 31)

        assertTrue(
            "API 31 proves deletion from a null getKey check even when deleteEntry throws",
            at31.keyDeleted
        )
        assertEquals(listOf(oldAlias), ScriptedAndroidKeyStore.deleteEntryCalls)
    }

    @Test
    fun legacySecretArtifactsPresentStillCombinesFilesAndAlias() {
        val firstRoot = tempFolder.newFolder("h10_alias_only")
        val firstContext = FakeFilesContext(firstRoot)
        ScriptedAndroidKeyStore.addKey(oldAlias, newAesKey())

        assertTrue(
            "a surviving legacy alias alone counts as an artifact",
            legacySecretArtifactsPresent(firstContext)
        )

        ScriptedAndroidKeyStore.reset()
        val secondRoot = tempFolder.newFolder("h10_xml_only")
        val secondContext = FakeFilesContext(secondRoot)
        writeFile(legacyXmlFile(secondRoot), "<map/>")

        assertTrue(
            "a legacy XML alone counts as an artifact",
            legacySecretArtifactsPresent(secondContext)
        )
    }
}
