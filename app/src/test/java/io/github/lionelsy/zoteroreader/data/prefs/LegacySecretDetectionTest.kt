package io.github.lionelsy.zoteroreader.data.prefs

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.Key
import java.security.KeyStore
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.Security
import java.security.cert.Certificate
import java.util.Collections
import java.util.Date
import java.util.Enumeration

/**
 * JVM behaviour of the production legacy-container detection helpers over a fake files context and
 * a fake AndroidKeyStore provider: `.bak`-only residue, alias-only residue, XML without the legacy
 * alias (unreadable) and XML with the alias (readable) must all be classified correctly without
 * creating or deleting any legacy alias.
 */
class LegacySecretDetectionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val provider = FakeAndroidKeyStoreProvider()

    @Before
    fun installFakeKeystore() {
        FakeAndroidKeyStoreSpi.aliases.clear()
        Security.removeProvider(provider.name)
        Security.addProvider(provider)
    }

    @After
    fun removeFakeKeystore() {
        Security.removeProvider(provider.name)
        FakeAndroidKeyStoreSpi.aliases.clear()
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

    private fun addLegacyAlias() {
        FakeAndroidKeyStoreSpi.aliases.add(SecretV2.OLD_MASTER_KEY_ALIAS)
    }

    @Test
    fun noArtifactsAreNotReportedAsLegacyContainerOrReadable() {
        val root = tempFolder.newFolder("no_artifacts")
        val context = FakeFilesContext(root)
        val reader = AndroidLegacySecretContainerReader(context)

        assertFalse(hasLegacyContainerFiles(context))
        assertFalse(legacySecretArtifactsPresent(context))
        assertFalse(legacySecretReadableContainerPresent(context))
        assertFalse(reader.exists())
        assertFalse(reader.artifactsPresent())
        assertFalse(reader.readableArtifactsPresent())
        assertTrue("detection must not create a legacy alias", FakeAndroidKeyStoreSpi.aliases.isEmpty())
    }

    @Test
    fun backupFileOnlyIsResidueButNotReadableInProductionDetection() {
        val root = tempFolder.newFolder("backup_only")
        writeFile(legacyBackupFile(root), "<map/>")
        val context = FakeFilesContext(root)
        val reader = AndroidLegacySecretContainerReader(context)

        assertTrue("the .bak sibling must count as legacy artifact", hasLegacyContainerFiles(context))
        assertFalse("a .bak alone is not the main legacy container", reader.exists())
        assertTrue(legacySecretArtifactsPresent(context))
        assertFalse(legacySecretReadableContainerPresent(context))
        assertTrue(reader.artifactsPresent())
        assertFalse(reader.readableArtifactsPresent())
        assertTrue(FakeAndroidKeyStoreSpi.aliases.isEmpty())
    }

    @Test
    fun legacyAliasOnlyIsResidueButNotReadableInProductionDetection() {
        val root = tempFolder.newFolder("alias_only")
        addLegacyAlias()
        val context = FakeFilesContext(root)
        val reader = AndroidLegacySecretContainerReader(context)

        assertFalse(hasLegacyContainerFiles(context))
        assertFalse(reader.exists())
        assertTrue("the old alias alone must count as legacy artifact", legacySecretArtifactsPresent(context))
        assertFalse(legacySecretReadableContainerPresent(context))
        assertTrue(reader.artifactsPresent())
        assertFalse("no XML means nothing is readable", reader.readableArtifactsPresent())
        assertTrue(FakeAndroidKeyStoreSpi.aliases.contains(SecretV2.OLD_MASTER_KEY_ALIAS))
    }

    @Test
    fun xmlWithoutLegacyAliasIsArtifactButNotReadableInProductionDetection() {
        val root = tempFolder.newFolder("xml_without_alias")
        writeFile(legacyXmlFile(root), "<map/>")
        val context = FakeFilesContext(root)
        val reader = AndroidLegacySecretContainerReader(context)

        assertTrue(hasLegacyContainerFiles(context))
        assertTrue(reader.exists())
        assertTrue(legacySecretArtifactsPresent(context))
        assertFalse(
            "XML without the old alias cannot be decrypted",
            legacySecretReadableContainerPresent(context)
        )
        assertTrue(reader.artifactsPresent())
        assertFalse(reader.readableArtifactsPresent())
        assertTrue(FakeAndroidKeyStoreSpi.aliases.isEmpty())
    }

    @Test
    fun xmlWithLegacyAliasIsReportedReadableInProductionDetection() {
        val root = tempFolder.newFolder("xml_with_alias")
        writeFile(legacyXmlFile(root), "<map/>")
        addLegacyAlias()
        val context = FakeFilesContext(root)
        val reader = AndroidLegacySecretContainerReader(context)

        assertTrue(hasLegacyContainerFiles(context))
        assertTrue(reader.exists())
        assertTrue(legacySecretArtifactsPresent(context))
        assertTrue(legacySecretReadableContainerPresent(context))
        assertTrue(reader.artifactsPresent())
        assertTrue(reader.readableArtifactsPresent())
        assertTrue(FakeAndroidKeyStoreSpi.aliases.contains(SecretV2.OLD_MASTER_KEY_ALIAS))
    }

    @Test
    fun backupFileWithLegacyAliasIsStillNotReadableWithoutMainXml() {
        val root = tempFolder.newFolder("backup_with_alias")
        writeFile(legacyBackupFile(root), "<map/>")
        addLegacyAlias()
        val context = FakeFilesContext(root)
        val reader = AndroidLegacySecretContainerReader(context)

        assertTrue(hasLegacyContainerFiles(context))
        assertFalse(reader.exists())
        assertTrue(legacySecretArtifactsPresent(context))
        assertFalse(
            "a .bak without the main XML is residue even when the old alias exists",
            legacySecretReadableContainerPresent(context)
        )
        assertTrue(reader.artifactsPresent())
        assertFalse(reader.readableArtifactsPresent())
    }

    @Test
    fun pathProbeFailureIsTreatedAsPresentAndReadableWhileLegacyAliasExists() {
        val root = tempFolder.newFolder("legacy_probe_error")
        val blocker = File(root, "blocker").apply { writeText("not a directory") }
        val blockedXml = File(
            blocker,
            "shared_prefs/${AppPreferences.SECRET_PREFS_NAME}.xml"
        )
        assertFalse(
            "precondition: Files.exists hides the stat error as absent",
            Files.exists(blockedXml.toPath(), LinkOption.NOFOLLOW_LINKS)
        )
        val context = FakeFilesContext(blocker)
        val reader = AndroidLegacySecretContainerReader(context)
        addLegacyAlias()

        assertTrue("a legacy stat error must count as files present", hasLegacyContainerFiles(context))
        assertTrue("a legacy stat error must count as artifacts present", legacySecretArtifactsPresent(context))
        assertTrue("a legacy stat error must be treated as present", reader.exists())
        assertTrue(reader.artifactsPresent())
        assertTrue(
            "a legacy stat error with the old alias present must be treated as readable",
            legacySecretReadableContainerPresent(context)
        )
        assertTrue(reader.readableArtifactsPresent())

        var destroyCalls = 0
        val coordinator = LegacySecretCleanupCoordinator(
            generalStore = InMemoryGeneralPrefsStore(),
            destroyLegacyContainer = {
                destroyCalls++
                ContainerDestruction(filesGone = false, keyDeleted = true)
            },
            legacyArtifactsPresent = { reader.artifactsPresent() },
            delaysMs = emptyList(),
            sleep = {},
            onRetry = {},
            legacyReadableContainerPresent = { reader.readableArtifactsPresent() }
        )

        val attempt = coordinator.retryForUserAction()

        assertTrue(attempt.attempted)
        assertTrue(
            "destroying a container that was readable before the stat error must be observable",
            attempt.destroyedReadableContainer
        )
        assertFalse(attempt.residualReadable)
        assertEquals(1, destroyCalls)

        FakeAndroidKeyStoreSpi.aliases.clear()
        assertFalse(
            "without the legacy alias nothing can be recovered",
            legacySecretReadableContainerPresent(context)
        )
        assertFalse(reader.readableArtifactsPresent())
        assertTrue("the path probe error still counts as an artifact", legacySecretArtifactsPresent(context))
    }
}

/** Fake KeyStoreSpi used only by [LegacySecretDetectionTest] to model the legacy alias. */
class FakeAndroidKeyStoreSpi : KeyStoreSpi() {
    override fun engineGetKey(alias: String?, password: CharArray?): Key? = null

    override fun engineGetCertificateChain(alias: String?): Array<Certificate>? = null

    override fun engineGetCertificate(alias: String?): Certificate? = null

    override fun engineGetCreationDate(alias: String?): Date? = null

    override fun engineSetKeyEntry(alias: String?, key: Key?, password: CharArray?, chain: Array<Certificate>?) = Unit

    override fun engineSetKeyEntry(alias: String?, key: ByteArray?, chain: Array<Certificate>?) = Unit

    override fun engineSetCertificateEntry(alias: String?, cert: Certificate?) = Unit

    override fun engineDeleteEntry(alias: String?) {
        if (alias != null) aliases.remove(alias)
    }

    override fun engineAliases(): Enumeration<String> =
        Collections.enumeration(ArrayList(aliases))

    override fun engineContainsAlias(alias: String?): Boolean =
        alias != null && aliases.contains(alias)

    override fun engineSize(): Int = aliases.size

    override fun engineIsKeyEntry(alias: String?): Boolean = engineContainsAlias(alias)

    override fun engineIsCertificateEntry(alias: String?): Boolean = false

    override fun engineGetCertificateAlias(cert: Certificate?): String? = null

    override fun engineStore(stream: OutputStream?, password: CharArray?) = Unit

    override fun engineLoad(stream: InputStream?, password: CharArray?) = Unit

    override fun engineLoad(param: KeyStore.LoadStoreParameter?) = Unit

    companion object {
        val aliases: MutableSet<String> = Collections.synchronizedSet(LinkedHashSet<String>())
    }
}

private class FakeAndroidKeyStoreProvider : Provider(
    "FakeAndroidKeyStoreProvider",
    1.0,
    "Test provider for legacy secret alias detection"
) {
    init {
        put("KeyStore.AndroidKeyStore", FakeAndroidKeyStoreSpi::class.java.name)
    }
}
