package io.github.lionelsy.zoteroreader.domain

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AppDatabase
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Modifier

/**
 * `AppDependencies` is the pure union of ten single-member leaf contracts. Each leaf keeps the
 * original member name and type of the container, declares nothing else, and carries no default
 * implementation, so `: AppDependencies by app` stand-ins resolve un-overridden members against
 * their delegation target instead of the real application object.
 *
 * The leaf contracts are inspected by class name and reflected signature so a missing leaf is
 * reported as an assertion failure rather than a class-loading error.
 */
class AppDependenciesContractTest {

    private data class LeafExpectation(
        val fqcn: String,
        val getterName: String,
        val returnTypeName: String
    )

    private val leafExpectations = listOf(
        LeafExpectation(
            "io.github.lionelsy.zoteroreader.domain.AppDatabaseSource",
            "getDatabase",
            "io.github.lionelsy.zoteroreader.data.db.AppDatabase"
        ),
        LeafExpectation(
            "io.github.lionelsy.zoteroreader.domain.AppPreferencesSource",
            "getPrefs",
            "io.github.lionelsy.zoteroreader.data.prefs.AppPreferences"
        ),
        LeafExpectation(
            "io.github.lionelsy.zoteroreader.domain.AppStringsSource",
            "getStrings",
            "io.github.lionelsy.zoteroreader.domain.AppStrings"
        ),
        LeafExpectation(
            "io.github.lionelsy.zoteroreader.domain.ZoteroSyncSource",
            "getZoteroSync",
            "io.github.lionelsy.zoteroreader.domain.ZoteroSyncService"
        ),
        LeafExpectation(
            "io.github.lionelsy.zoteroreader.domain.OneDriveAuthSource",
            "getOneDriveAuth",
            "io.github.lionelsy.zoteroreader.domain.OneDriveAuthService"
        ),
        LeafExpectation(
            "io.github.lionelsy.zoteroreader.domain.OneDriveFileSource",
            "getOneDriveFiles",
            "io.github.lionelsy.zoteroreader.domain.OneDriveFileService"
        ),
        LeafExpectation(
            "io.github.lionelsy.zoteroreader.domain.NoteImageSource",
            "getNoteImages",
            "io.github.lionelsy.zoteroreader.domain.NoteImageLocalService"
        ),
        LeafExpectation(
            "io.github.lionelsy.zoteroreader.domain.PdfCacheSource",
            "getPdfCache",
            "io.github.lionelsy.zoteroreader.domain.PdfCacheService"
        ),
        LeafExpectation(
            "io.github.lionelsy.zoteroreader.domain.ExternalOpenerSource",
            "getExternalOpener",
            "io.github.lionelsy.zoteroreader.domain.ExternalPdfOpenerService"
        ),
        LeafExpectation(
            "io.github.lionelsy.zoteroreader.domain.AppUpdateSource",
            "getAppUpdates",
            "io.github.lionelsy.zoteroreader.domain.AppUpdateService"
        )
    )

    @Test
    fun appDependenciesInheritsEveryLeafContractWithExactMembers() {
        val appDependencies = AppDependencies::class.java
        leafExpectations.forEach { expectation ->
            val leaf = runCatching { Class.forName(expectation.fqcn) }.getOrNull()
            assertNotNull("leaf interface ${expectation.fqcn} must exist", leaf)
            leaf!!
            assertTrue("${expectation.fqcn} must be an interface", leaf.isInterface)
            assertTrue(
                "${expectation.fqcn} must be a parent interface of AppDependencies",
                leaf.isAssignableFrom(appDependencies)
            )
            val declared = leaf.declaredMethods.sortedBy { it.name }
            assertEquals(
                "${expectation.fqcn} must declare exactly one member",
                listOf(expectation.getterName),
                declared.map { it.name }
            )
            val getter = declared.single()
            assertTrue(
                "${expectation.fqcn}.${expectation.getterName} must be abstract",
                Modifier.isAbstract(getter.modifiers)
            )
            assertTrue(
                "${expectation.fqcn}.${expectation.getterName} must be public",
                Modifier.isPublic(getter.modifiers)
            )
            assertEquals(
                "${expectation.fqcn}.${expectation.getterName} must take no parameters",
                0,
                getter.parameterCount
            )
            assertEquals(
                "${expectation.fqcn}.${expectation.getterName} return type",
                expectation.returnTypeName,
                getter.returnType.name
            )
            assertTrue(
                "${expectation.fqcn} must declare no fields",
                leaf.declaredFields.isEmpty()
            )
            assertTrue(
                "${expectation.fqcn} must not carry a DefaultImpls class",
                leaf.declaredClasses.none { it.simpleName == "DefaultImpls" }
            )
        }
    }

    @Test
    fun appDependenciesDeclaresNoOwnMembersOrDefaults() {
        val appDependencies = AppDependencies::class.java
        assertTrue(
            "AppDependencies must not declare its own methods: " +
                appDependencies.declaredMethods.map { it.name }.sorted(),
            appDependencies.declaredMethods.isEmpty()
        )
        assertTrue(
            "AppDependencies must not declare its own fields: " +
                appDependencies.declaredFields.map { it.name }.sorted(),
            appDependencies.declaredFields.isEmpty()
        )
        assertTrue(
            "AppDependencies must not declare nested classes or DefaultImpls: " +
                appDependencies.declaredClasses.map { it.name }.sorted(),
            appDependencies.declaredClasses.isEmpty()
        )
    }

    @Test
    fun byAppDelegationHonoursExplicitOverridesAndForwardsEverythingElse() {
        val app = ThrowingAppDependencies()
        val ownStrings = ResourceFileAppStrings()
        val fakeUpdates = FakeAppUpdateService
        val standIn = StringsAndUpdatesStandIn(app, ownStrings, fakeUpdates)

        assertSame("explicit strings override must win over delegation", ownStrings, standIn.strings)
        assertSame(
            "explicit appUpdates override must win over delegation",
            fakeUpdates,
            standIn.appUpdates
        )

        val explicitOverrides = setOf("strings", "appUpdates")
        val delegatedGetters = AppDependencies::class.java.methods
            .filter { getter ->
                getter.parameterCount == 0 &&
                    getter.name.startsWith("get") &&
                    getter.declaringClass != Any::class.java &&
                    propertyNameOf(getter.name) !in explicitOverrides
            }
            .sortedBy { it.name }
        assertTrue(
            "AppDependencies must expose delegated members to exercise the stand-in",
            delegatedGetters.isNotEmpty()
        )
        delegatedGetters.forEach { getter ->
            val thrown: Throwable = try {
                val result = getter.invoke(standIn)
                throw AssertionError(
                    "${getter.name} must reach ThrowingAppDependencies, but returned $result"
                )
            } catch (error: InvocationTargetException) {
                error.targetException
            }
            assertTrue(
                "${getter.name} must reach ThrowingAppDependencies and throw UnexpectedMemberAccess, " +
                    "but got $thrown",
                thrown is UnexpectedMemberAccess
            )
            assertEquals(
                "${getter.name} must forward to the matching member of the delegate",
                propertyNameOf(getter.name),
                (thrown as UnexpectedMemberAccess).member
            )
        }
    }

    private fun propertyNameOf(getterName: String): String =
        getterName.removePrefix("get").replaceFirstChar { it.lowercase() }

    private class UnexpectedMemberAccess(val member: String) : AssertionError("unexpected access to $member")

    private object FakeAppUpdateService : AppUpdateService {
        override val releasesPageUrl: String = "fake-releases-page"

        override suspend fun checkForUpdate(): AppUpdateCheckResult =
            throw UnsupportedOperationException("the stand-in never performs update checks")
    }

    private class ThrowingAppDependencies : AppDependencies {
        override val database: AppDatabase get() = throw UnexpectedMemberAccess("database")
        override val prefs: AppPreferences get() = throw UnexpectedMemberAccess("prefs")
        override val strings: AppStrings get() = throw UnexpectedMemberAccess("strings")
        override val zoteroSync: ZoteroSyncService get() = throw UnexpectedMemberAccess("zoteroSync")
        override val oneDriveAuth: OneDriveAuthService get() = throw UnexpectedMemberAccess("oneDriveAuth")
        override val oneDriveFiles: OneDriveFileService get() = throw UnexpectedMemberAccess("oneDriveFiles")
        override val noteImages: NoteImageLocalService get() = throw UnexpectedMemberAccess("noteImages")
        override val pdfCache: PdfCacheService get() = throw UnexpectedMemberAccess("pdfCache")
        override val externalOpener: ExternalPdfOpenerService get() =
            throw UnexpectedMemberAccess("externalOpener")
        override val appUpdates: AppUpdateService get() = throw UnexpectedMemberAccess("appUpdates")
    }

    private class StringsAndUpdatesStandIn(
        private val app: AppDependencies,
        override val strings: AppStrings,
        override val appUpdates: AppUpdateService
    ) : AppDependencies by app
}
