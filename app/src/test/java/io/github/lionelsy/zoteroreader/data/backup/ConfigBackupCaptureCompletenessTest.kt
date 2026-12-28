package io.github.lionelsy.zoteroreader.data.backup

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.GeneralPrefsStore
import io.github.lionelsy.zoteroreader.data.prefs.InMemoryGeneralPrefsStore
import io.github.lionelsy.zoteroreader.data.prefs.OneDriveScopeStatus
import io.github.lionelsy.zoteroreader.data.prefs.OneDriveSessionMaterialState
import io.github.lionelsy.zoteroreader.data.prefs.PersistentFakeSecretStore
import io.github.lionelsy.zoteroreader.data.prefs.SecretStore
import io.github.lionelsy.zoteroreader.data.prefs.SecretBatchCommitOutcome
import io.github.lionelsy.zoteroreader.data.prefs.SecretReadHealth
import io.github.lionelsy.zoteroreader.data.prefs.TestGeneralPrefsStore
import io.github.lionelsy.zoteroreader.data.prefs.ZoteroIdentityCommitOutcome
import io.github.lionelsy.zoteroreader.data.prefs.ZoteroIdentitySnapshot
import io.github.lionelsy.zoteroreader.data.prefs.persistentPrefs
import io.github.lionelsy.zoteroreader.domain.OneDriveAccountInfo
import io.github.lionelsy.zoteroreader.ui.ConfigBackupExport
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import javax.crypto.AEADBadTagException

/**
 * H2-02 red-newapi tests for strict config-backup capture, export mapping and apply/rollback
 * apply-pending markers.
 */
class ConfigBackupCaptureCompletenessTest {

    private val strings = ResourceFileAppStrings()

    private fun prefsFor(fake: PersistentFakeSecretStore, general: GeneralPrefsStore): AppPreferences =
        AppPreferences.createForTesting(
            secretStore = fake,
            generalStore = general,
            strings = strings
        )

    private fun seedNewFormatOneDrive(
        fake: PersistentFakeSecretStore,
        base: InMemoryGeneralPrefsStore,
        access: String = "new-access",
        refresh: String = "new-refresh",
        expiresAt: Long = 1_800_000_000_000L,
        email: String = "new@example.com",
        display: String = "New User",
        scope: OneDriveScopeStatus = OneDriveScopeStatus.VERIFIED_READ_ONLY,
        commitId: String = "new-commit",
        issued: String? = "client-a",
        configuredClientId: String? = "client-a",
        basePath: String = "Zotero/storage",
        marker: String? = null,
        applyPending: String? = null
    ) {
        fake.seedString(AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN, access)
        fake.seedString(AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN, refresh)
        fake.seedLong(AppPreferences.SECRET_ONEDRIVE_TOKEN_EXPIRES_AT, expiresAt)
        fake.seedString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL, email)
        fake.seedString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME, display)
        fake.seedString(AppPreferences.SECRET_ONEDRIVE_SCOPE_STATUS, scope.persistedValue)
        fake.seedString(AppPreferences.SECRET_ONEDRIVE_SESSION_COMMIT_ID, commitId)
        if (configuredClientId != null) base.putString(AppPreferences.KEY_ONEDRIVE_CLIENT_ID, configuredClientId)
        base.putString(AppPreferences.KEY_ONEDRIVE_BASE_PATH, basePath)
        if (issued != null) base.putString(AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID, issued)
        if (marker != null) base.putString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING, marker)
        if (applyPending != null) base.putString(AppPreferences.KEY_ONEDRIVE_SESSION_APPLY_PENDING, applyPending)
    }

    private fun seedLegacyOneDrive(
        fake: PersistentFakeSecretStore,
        base: InMemoryGeneralPrefsStore,
        access: String = "legacy-access",
        refresh: String = "legacy-refresh",
        expiresAt: Long = 1_800_000_000_000L,
        email: String = "legacy@example.com",
        display: String = "Legacy User",
        legacyScope: OneDriveScopeStatus? = OneDriveScopeStatus.VERIFIED_READ_ONLY,
        configuredClientId: String? = "legacy-client",
        basePath: String = "Zotero/legacy",
        issued: String? = null,
        marker: String? = null,
        applyPending: String? = null
    ) {
        fake.seedString(AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN, access)
        fake.seedString(AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN, refresh)
        fake.seedLong(AppPreferences.SECRET_ONEDRIVE_TOKEN_EXPIRES_AT, expiresAt)
        fake.seedString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL, email)
        fake.seedString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME, display)
        if (configuredClientId != null) base.putString(AppPreferences.KEY_ONEDRIVE_CLIENT_ID, configuredClientId)
        base.putString(AppPreferences.KEY_ONEDRIVE_BASE_PATH, basePath)
        if (legacyScope != null) base.putString(AppPreferences.KEY_ONEDRIVE_SCOPE_STATUS, legacyScope.persistedValue)
        if (issued != null) base.putString(AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID, issued)
        if (marker != null) base.putString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING, marker)
        if (applyPending != null) base.putString(AppPreferences.KEY_ONEDRIVE_SESSION_APPLY_PENDING, applyPending)
    }

    private fun seedZoteroNewFormat(
        fake: PersistentFakeSecretStore,
        general: GeneralPrefsStore,
        apiKey: String = "KEY",
        userId: String = "111",
        username: String = "old-user",
        readOnly: Boolean = false,
        activeId: String = "A",
        secretCommitId: String = activeId
    ) {
        fake.seedString(AppPreferences.SECRET_ZOTERO_API_KEY, apiKey)
        general.putString(AppPreferences.KEY_ZOTERO_USER_ID, userId)
        general.putString(AppPreferences.KEY_ZOTERO_USERNAME, username)
        general.putBoolean(AppPreferences.KEY_ZOTERO_READ_ONLY_VERIFIED, readOnly)
        general.putString(AppPreferences.KEY_ZOTERO_IDENTITY_COMMIT_ID, activeId)
        fake.seedString(AppPreferences.SECRET_ZOTERO_IDENTITY_COMMIT_ID, secretCommitId)
    }

    private fun seedOneDriveSession(
        fake: PersistentFakeSecretStore,
        access: String = "seed-access",
        refresh: String = "seed-refresh",
        expiresAt: Long = 1_800_000_000_000L,
        email: String = "seed@example.com",
        display: String = "Seed User"
    ) {
        fake.seedString(AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN, access)
        fake.seedString(AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN, refresh)
        fake.seedLong(AppPreferences.SECRET_ONEDRIVE_TOKEN_EXPIRES_AT, expiresAt)
        fake.seedString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL, email)
        fake.seedString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME, display)
    }

    private fun clearOneDriveSecrets(fake: PersistentFakeSecretStore) {
        fake.removeKeys(
            AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN,
            AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN,
            AppPreferences.SECRET_ONEDRIVE_TOKEN_EXPIRES_AT,
            AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL,
            AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME,
            AppPreferences.SECRET_ONEDRIVE_SCOPE_STATUS,
            AppPreferences.SECRET_ONEDRIVE_SESSION_COMMIT_ID
        )
    }

    private class HookedSecretStore(
        private val delegate: PersistentFakeSecretStore
    ) : SecretStore by delegate {
        var afterExpiresRead: (() -> Unit)? = null

        override fun getLong(key: String, defaultValue: Long): Long {
            val value = delegate.getLong(key, defaultValue)
            if (key == AppPreferences.SECRET_ONEDRIVE_TOKEN_EXPIRES_AT) {
                val hook = afterExpiresRead
                afterExpiresRead = null
                hook?.invoke()
            }
            return value
        }
    }

    private class HookedGeneralStore(
        private val base: GeneralPrefsStore
    ) : GeneralPrefsStore by base {
        var armed = false
        var clientIdReadHook: (() -> Unit)? = null
        private var clientIdReads = 0

        override fun getString(key: String): String? {
            if (armed && key == AppPreferences.KEY_ONEDRIVE_CLIENT_ID) {
                clientIdReads += 1
                if (clientIdReads >= 2) {
                    val hook = clientIdReadHook
                    clientIdReadHook = null
                    hook?.invoke()
                }
            }
            return base.getString(key)
        }
    }

    private fun assertZoteroPendingCleared(general: GeneralPrefsStore) {
        assertNull(general.getString(AppPreferences.KEY_ZOTERO_IDENTITY_PENDING_COMMIT_ID))
        assertNull(general.getString(AppPreferences.KEY_ZOTERO_IDENTITY_PENDING_INTENT_READY))
        assertNull(general.getString(AppPreferences.KEY_ZOTERO_IDENTITY_PENDING_OLD_COMMIT_ID))
        assertNull(general.getString(AppPreferences.KEY_ZOTERO_IDENTITY_PENDING_USER_ID))
        assertNull(general.getString(AppPreferences.KEY_ZOTERO_IDENTITY_PENDING_USERNAME))
        assertNull(general.getString(AppPreferences.KEY_ZOTERO_IDENTITY_PENDING_READ_ONLY))
        assertNull(general.getString(AppPreferences.KEY_ZOTERO_IDENTITY_PENDING_HAD_PREVIOUS_KEY))
    }

    private fun applyOutcome(prefs: AppPreferences, payload: ConfigBackupPayload): Throwable? =
        runCatching { ConfigBackupManager.apply(prefs, payload, strings) }.exceptionOrNull()

    @Test
    fun captureWithTransientReadFailureThrowsCaptureIncomplete() {
        val f = OldStateFixture(strings)
        f.fake.getFailure = { key ->
            if (key == AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN) {
                IOException("read busy")
            } else {
                null
            }
        }

        val error = assertThrows(ConfigBackupException::class.java) {
            ConfigBackupManager.capture(f.prefs, nowMillis = 1L)
        }

        assertTrue(
            "expected ConfigBackupCaptureIncompleteException, got ${error.javaClass.name}",
            error is ConfigBackupCaptureIncompleteException
        )
    }

    @Test
    fun captureWhenNewFormatSessionIsClearedByConcurrentClientIdChange_omitsOldCredentials() {
        val fake = PersistentFakeSecretStore(strings)
        val base = InMemoryGeneralPrefsStore()
        seedNewFormatOneDrive(
            fake = fake,
            base = base,
            access = "old-access",
            refresh = "old-refresh",
            expiresAt = 1_800_000_000_000L,
            email = "old@example.com",
            display = "Old User",
            commitId = "old-commit",
            issued = "client-a",
            configuredClientId = "client-a",
            basePath = "Old/Path"
        )
        val hooked = HookedSecretStore(fake)
        val prefs = AppPreferences.createForTesting(
            secretStore = hooked,
            generalStore = TestGeneralPrefsStore(base),
            strings = strings
        )
        hooked.afterExpiresRead = {
            clearOneDriveSecrets(fake)
            base.putString(AppPreferences.KEY_ONEDRIVE_CLIENT_ID, "client-b")
            base.putString(AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID, "client-b")
        }

        val payload = ConfigBackupManager.capture(prefs, nowMillis = 1L)

        val oneDrive = requireNotNull(payload.oneDrive)
        assertEquals("client-b", oneDrive.clientId)
        assertNull(oneDrive.refreshToken)
        assertNull(oneDrive.accountEmail)
        assertNull(oneDrive.accountDisplayName)
    }

    @Test
    fun captureWhenLegacySessionIsClearedByConcurrentClientIdChange_omitsOldCredentials() {
        val fake = PersistentFakeSecretStore(strings)
        val base = InMemoryGeneralPrefsStore()
        seedLegacyOneDrive(
            fake = fake,
            base = base,
            access = "old-access",
            refresh = "old-refresh",
            email = "old@example.com",
            display = "Old User",
            legacyScope = OneDriveScopeStatus.VERIFIED_READ_ONLY,
            configuredClientId = "client-a",
            basePath = "Old/Path",
            issued = null
        )
        val hooked = HookedSecretStore(fake)
        val prefs = AppPreferences.createForTesting(
            secretStore = hooked,
            generalStore = TestGeneralPrefsStore(base),
            strings = strings
        )
        hooked.afterExpiresRead = {
            clearOneDriveSecrets(fake)
            base.putString(AppPreferences.KEY_ONEDRIVE_CLIENT_ID, "client-b")
            base.removeKeys(AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID)
        }

        val payload = ConfigBackupManager.capture(prefs, nowMillis = 1L)

        val oneDrive = requireNotNull(payload.oneDrive)
        assertEquals("client-b", oneDrive.clientId)
        assertNull(oneDrive.refreshToken)
        assertNull(oneDrive.accountEmail)
        assertNull(oneDrive.accountDisplayName)
    }

    @Test
    fun captureWhenClientIdChangesDuringSnapshotRead_neverPairsNewIdWithOldSession() {
        val fake = PersistentFakeSecretStore(strings)
        val base = InMemoryGeneralPrefsStore()
        seedLegacyOneDrive(
            fake = fake,
            base = base,
            access = "old-access",
            refresh = "old-refresh",
            email = "old@example.com",
            display = "Old User",
            legacyScope = OneDriveScopeStatus.VERIFIED_READ_ONLY,
            configuredClientId = "client-a",
            basePath = "Old/Path",
            issued = null
        )
        val general = HookedGeneralStore(base)
        val prefs = AppPreferences.createForTesting(
            secretStore = fake,
            generalStore = general,
            strings = strings
        )
        var transitions = 0
        general.clientIdReadHook = {
            transitions += 1
            clearOneDriveSecrets(fake)
            base.putString(AppPreferences.KEY_ONEDRIVE_CLIENT_ID, "client-b")
            base.removeKeys(AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID)
        }
        general.armed = true

        val payload = ConfigBackupManager.capture(prefs, nowMillis = 1L)

        val oneDrive = requireNotNull(payload.oneDrive)
        assertEquals(1, transitions)
        assertEquals("client-b", oneDrive.clientId)
        assertNull(oneDrive.refreshToken)
        assertNull(oneDrive.accountEmail)
        assertNull(oneDrive.accountDisplayName)
    }

    @Test
    fun captureWithPendingOneDriveCommitMarkerThrowsCaptureIncomplete() {
        // A: an old legacy complete session with a pending commit marker cannot be captured.
        val f = OldStateFixture(strings)
        f.general.putString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING, "p")
        assertThrows(ConfigBackupCaptureIncompleteException::class.java) {
            ConfigBackupManager.capture(f.prefs, nowMillis = 1L)
        }

        // B: a cleanup failure at startup keeps the marker and quarantines the session; a healthy
        // restart clears the stale marker and the old material, and the full mismatch cleanup
        // also clears the issued client id.
        val fakeB = PersistentFakeSecretStore(strings)
        val baseB = InMemoryGeneralPrefsStore()
        seedNewFormatOneDrive(
            fake = fakeB,
            base = baseB,
            access = "restart-access",
            refresh = "restart-refresh",
            expiresAt = 1_800_000_000_000L,
            email = "restart@example.com",
            display = "Restart User",
            commitId = "restart-commit",
            issued = "client-a",
            configuredClientId = "client-a",
            marker = "stale-marker"
        )
        val generalB = TestGeneralPrefsStore(baseB)
        fakeB.removeFailure = { keys ->
            if (keys.isNotEmpty()) IOException("remove busy") else null
        }

        val prefsB1 = prefsFor(fakeB, generalB)

        assertTrue(prefsB1.oneDriveSessionQuarantined)
        assertEquals(
            "stale-marker",
            generalB.getString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING)
        )
        assertEquals("client-a", prefsB1.oneDriveIssuedClientId)
        assertEquals("restart-access", fakeB.peekString(AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN))
        assertThrows(ConfigBackupCaptureIncompleteException::class.java) {
            ConfigBackupManager.capture(prefsB1, nowMillis = 1L)
        }

        fakeB.removeFailure = null
        val prefsB2 = prefsFor(fakeB, generalB)

        assertFalse(prefsB2.oneDriveSessionQuarantined)
        assertNull(generalB.getString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING))
        assertNull(prefsB2.oneDriveAccessToken)
        assertNull(prefsB2.oneDriveRefreshToken)
        assertNull(prefsB2.oneDriveAccountEmail)
        assertNull(prefsB2.oneDriveAccountDisplayName)
        assertEquals(0L, prefsB2.oneDriveTokenExpiresAt)
        assertEquals(OneDriveScopeStatus.UNVERIFIED, prefsB2.oneDriveScopeStatus)
        assertNull(
            "the full mismatch cleanup clears the issued client id",
            prefsB2.oneDriveIssuedClientId
        )
        val payloadB = ConfigBackupManager.capture(prefsB2, nowMillis = 1L)
        assertEquals("client-a", payloadB.oneDrive?.clientId)
        assertNull(payloadB.oneDrive?.refreshToken)

        // C: a write failure on the secret scope degrades the store and fails capture.
        val fakeC = PersistentFakeSecretStore(strings)
        val baseC = InMemoryGeneralPrefsStore()
        seedNewFormatOneDrive(
            fake = fakeC,
            base = baseC,
            access = "c-access",
            refresh = "c-refresh",
            expiresAt = 1_800_000_000_000L,
            email = "c@example.com",
            display = "C User",
            commitId = "commit-c",
            issued = "client-a",
            configuredClientId = "client-a"
        )
        val generalC = TestGeneralPrefsStore(baseC)
        val prefsC = prefsFor(fakeC, generalC)
        fakeC.writeFailure = { key, _ ->
            if (key == AppPreferences.SECRET_ONEDRIVE_SCOPE_STATUS) {
                AEADBadTagException("corrupt scope")
            } else {
                null
            }
        }

        prefsC.oneDriveScopeStatus = OneDriveScopeStatus.VERIFIED_READ_ONLY

        assertEquals(SecretReadHealth.UNKNOWN, prefsC.secretReadHealth())
        assertThrows(ConfigBackupCaptureIncompleteException::class.java) {
            ConfigBackupManager.capture(prefsC, nowMillis = 1L)
        }
        fakeC.writeFailure = null

        // D: a parked setter delete makes the session material state unknown and fails capture.
        val fakeD = PersistentFakeSecretStore(strings)
        val baseD = InMemoryGeneralPrefsStore()
        seedNewFormatOneDrive(
            fake = fakeD,
            base = baseD,
            access = "d-access",
            refresh = "d-refresh",
            expiresAt = 1_800_000_000_000L,
            email = "d@example.com",
            display = "D User",
            commitId = "commit-d",
            issued = "client-a",
            configuredClientId = "client-a"
        )
        val generalD = TestGeneralPrefsStore(baseD)
        val prefsD = prefsFor(fakeD, generalD)
        fakeD.writeFailure = { key, value ->
            if (key == AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN && value == null) {
                IOException("write busy")
            } else {
                null
            }
        }

        prefsD.oneDriveAccessToken = null

        assertTrue(prefsD.hasParkedSecretWrites)
        assertThrows(ConfigBackupCaptureIncompleteException::class.java) {
            ConfigBackupManager.capture(prefsD, nowMillis = 1L)
        }
        fakeD.writeFailure = null
    }

    @Test
    fun captureWithIncompleteOneDriveMetadataThrowsCaptureIncomplete() {
        // A: secret scope without a commit id and issuer makes the oneDrive snapshot incomplete.
        val f = OldStateFixture(strings)
        f.prefs.oneDriveScopeStatus = OneDriveScopeStatus.VERIFIED_READ_ONLY

        val snapshotA = f.prefs.readOneDriveSessionSnapshot()

        assertFalse(snapshotA.complete)
        assertThrows(ConfigBackupCaptureIncompleteException::class.java) {
            ConfigBackupManager.capture(f.prefs, nowMillis = 1L)
        }

        // B: restarting on the same disk migrates the half-migrated scope back to the legacy
        // general key, deletes the secret scope and makes the timeout snapshot complete.
        val restarted = AppPreferences.createForTesting(
            secretStore = f.fake,
            generalStore = f.general,
            strings = strings
        )

        assertEquals(
            OneDriveScopeStatus.VERIFIED_READ_ONLY.persistedValue,
            f.general.getString(AppPreferences.KEY_ONEDRIVE_SCOPE_STATUS)
        )
        assertNull(f.fake.peekString(AppPreferences.SECRET_ONEDRIVE_SCOPE_STATUS))
        val snapshotB = restarted.readOneDriveSessionSnapshot()
        assertTrue(snapshotB.complete)
        assertEquals(OneDriveScopeStatus.VERIFIED_READ_ONLY, snapshotB.scopeStatus)
        assertEquals(OneDriveScopeStatus.VERIFIED_READ_ONLY, restarted.oneDriveScopeStatus)
        val payloadB = ConfigBackupManager.capture(restarted, nowMillis = 1L)
        assertEquals(OldAccountState.REFRESH_TOKEN, payloadB.oneDrive?.refreshToken)
        assertNull(f.fake.peekString(AppPreferences.SECRET_ONEDRIVE_SCOPE_STATUS))
        assertNull(f.fake.peekString(AppPreferences.SECRET_ONEDRIVE_SESSION_COMMIT_ID))
        assertNull(f.general.getString(AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID))
        assertNull(f.general.getString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING))
        assertNull(f.general.getString(AppPreferences.KEY_ONEDRIVE_SESSION_APPLY_PENDING))
    }

    @Test
    fun captureWithIssuerMismatchSanitizesSessionAndKeepsClientConfig() {
        // A: an old-issuer session is sanitized while clientId/basePath and Zotero stay intact.
        val fakeA = PersistentFakeSecretStore(strings)
        val baseA = InMemoryGeneralPrefsStore()
        seedNewFormatOneDrive(
            fake = fakeA,
            base = baseA,
            access = "old-access",
            refresh = "old-refresh",
            expiresAt = 1_800_000_000_000L,
            email = "old@example.com",
            display = "Old User",
            scope = OneDriveScopeStatus.VERIFIED_READ_ONLY,
            commitId = "commit-old",
            issued = "old-client",
            configuredClientId = "new-client",
            basePath = "Zotero/Keep"
        )
        fakeA.seedString(AppPreferences.SECRET_ZOTERO_API_KEY, "ZKEY")
        baseA.putString(AppPreferences.KEY_ZOTERO_USER_ID, "111")
        baseA.putString(AppPreferences.KEY_ZOTERO_USERNAME, "alice")
        baseA.putBoolean(AppPreferences.KEY_ZOTERO_READ_ONLY_VERIFIED, true)
        val generalA = TestGeneralPrefsStore(baseA)
        val prefsA = prefsFor(fakeA, generalA)

        val snapshotA = prefsA.readOneDriveSessionSnapshot()
        assertTrue(snapshotA.complete)
        assertTrue(snapshotA.issuerMismatch)

        val payloadA = ConfigBackupManager.capture(prefsA, nowMillis = 1L)

        assertEquals("new-client", payloadA.oneDrive?.clientId)
        assertEquals("Zotero/Keep", payloadA.oneDrive?.basePath)
        assertNull(payloadA.oneDrive?.refreshToken)
        assertNull(payloadA.oneDrive?.accountEmail)
        assertNull(payloadA.oneDrive?.accountDisplayName)
        assertEquals("ZKEY", payloadA.zotero?.apiKey)
        assertEquals("111", payloadA.zotero?.userId)
        assertEquals("alice", payloadA.zotero?.username)
        assertTrue(payloadA.zotero?.readOnlyVerified == true)

        // B: a brand-new legacy complete fixture keeps its refresh token and creates no metadata.
        val fakeB = PersistentFakeSecretStore(strings)
        val baseB = InMemoryGeneralPrefsStore()
        seedLegacyOneDrive(
            fake = fakeB,
            base = baseB,
            access = "legacy-access",
            refresh = "legacy-refresh",
            expiresAt = 1_800_000_000_000L,
            email = "legacy@example.com",
            display = "Legacy User",
            legacyScope = OneDriveScopeStatus.VERIFIED_READ_ONLY,
            configuredClientId = "legacy-client",
            basePath = "Zotero/legacy"
        )
        val generalB = TestGeneralPrefsStore(baseB)
        val prefsB = prefsFor(fakeB, generalB)

        val snapshotB = prefsB.readOneDriveSessionSnapshot()
        assertTrue(snapshotB.complete)
        assertEquals(OneDriveScopeStatus.VERIFIED_READ_ONLY, snapshotB.scopeStatus)
        assertNull(snapshotB.issuerClientId)
        assertNull(snapshotB.commitId)
        val payloadB = ConfigBackupManager.capture(prefsB, nowMillis = 1L)
        assertEquals("legacy-refresh", payloadB.oneDrive?.refreshToken)
        assertEquals("legacy-client", payloadB.oneDrive?.clientId)
        assertEquals("Zotero/legacy", payloadB.oneDrive?.basePath)
        assertNull(fakeB.peekString(AppPreferences.SECRET_ONEDRIVE_SCOPE_STATUS))
        assertNull(fakeB.peekString(AppPreferences.SECRET_ONEDRIVE_SESSION_COMMIT_ID))
        assertNull(generalB.getString(AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID))
        assertNull(generalB.getString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING))
        assertNull(generalB.getString(AppPreferences.KEY_ONEDRIVE_SESSION_APPLY_PENDING))
        assertEquals(
            OneDriveScopeStatus.VERIFIED_READ_ONLY.persistedValue,
            generalB.getString(AppPreferences.KEY_ONEDRIVE_SCOPE_STATUS)
        )
    }

    @Test
    fun captureWithMismatchedZoteroMarkersThrowsCaptureIncomplete() {
        val fake = PersistentFakeSecretStore(strings)
        val general = TestGeneralPrefsStore()
        seedZoteroNewFormat(fake, general, apiKey = "KEY", activeId = "A", secretCommitId = "A")
        val prefs = persistentPrefs(strings, fake, general)
        // Diverge the secret commit id after construction; the active id remains A.
        fake.seedString(AppPreferences.SECRET_ZOTERO_IDENTITY_COMMIT_ID, "B")

        val zoteroSnapshot = prefs.readZoteroIdentitySnapshot()

        assertFalse(zoteroSnapshot.complete)
        assertNull(zoteroSnapshot.pendingCommitId)
        assertFalse(zoteroSnapshot.recoveryRequired)
        assertFalse(zoteroSnapshot.applyPending)
        assertEquals("KEY", zoteroSnapshot.apiKey)
        assertEquals("111", zoteroSnapshot.userId)
        assertEquals("old-user", zoteroSnapshot.username)
        assertFalse(zoteroSnapshot.readOnlyVerified)
        assertTrue(prefs.readOneDriveSessionSnapshot().complete)
        assertThrows(ConfigBackupCaptureIncompleteException::class.java) {
            ConfigBackupManager.capture(prefs, nowMillis = 1L)
        }
    }

    @Test
    fun exportMapsCaptureIncompleteToLocalizedMessageWithoutEncoding() = runBlocking {
        var encodeCalls = 0
        val export = ConfigBackupExport(
            capture = { throw ConfigBackupCaptureIncompleteException() },
            encode = {
                encodeCalls++
                byteArrayOf()
            },
            readProgress = { ReadingProgressConfigBackup() },
            strings = strings
        )

        val result = export.export(false)

        assertTrue("expected the export to fail", result.isFailure)
        assertEquals("a capture failure must not encode any payload", 0, encodeCalls)
        val error = result.exceptionOrNull()
        assertTrue(
            "expected ConfigBackupException, got ${error?.javaClass?.name}: $error",
            error is ConfigBackupException
        )
        assertEquals(
            strings[R.string.settings_backup_credentials_incomplete],
            error?.message
        )
    }

    @Test
    fun applyOnedriveRestoreWritesOriginAndCommitMarker() {
        val f = OldStateFixture(strings)
        var zoteroApplyPendingAtKeyWrite: String? = null
        var oneDriveApplyPendingAtRefreshWrite: String? = null
        f.fake.afterPutString = { key, value ->
            if (key == AppPreferences.SECRET_ZOTERO_API_KEY && value == "KEY_BOB") {
                zoteroApplyPendingAtKeyWrite =
                    f.general.getString(AppPreferences.KEY_ZOTERO_IDENTITY_APPLY_PENDING)
            }
            if (key == AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN && value == "backup-refresh") {
                oneDriveApplyPendingAtRefreshWrite =
                    f.general.getString(AppPreferences.KEY_ONEDRIVE_SESSION_APPLY_PENDING)
            }
        }

        val report = ConfigBackupManager.apply(f.prefs, fullBackup(), strings)

        assertTrue(report.restoredZotero)
        assertTrue(report.restoredOneDrive)
        assertTrue(report.restoredPreferences)
        assertEquals(
            "the Zotero apply-pending marker must be durable before the first credential write",
            "true",
            zoteroApplyPendingAtKeyWrite
        )
        assertEquals(
            "the OneDrive apply-pending marker must be durable before the first credential write",
            "true",
            oneDriveApplyPendingAtRefreshWrite
        )
        assertNull(f.general.getString(AppPreferences.KEY_ZOTERO_IDENTITY_APPLY_PENDING))
        assertNull(f.general.getString(AppPreferences.KEY_ONEDRIVE_SESSION_APPLY_PENDING))
        assertNull(f.general.getString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING))
        assertEquals("backup-client", f.prefs.oneDriveIssuedClientId)
        assertEquals("backup-client", f.general.getString(AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID))
        assertNull(f.general.getString(AppPreferences.KEY_ONEDRIVE_SCOPE_STATUS))
        val commitId = f.fake.peekString(AppPreferences.SECRET_ONEDRIVE_SESSION_COMMIT_ID)
        assertNotNull(commitId)
        assertTrue(commitId!!.isNotBlank())
        assertEquals(commitId, f.prefs.oneDriveSessionCommitId)
        assertEquals(OneDriveScopeStatus.UNVERIFIED, f.prefs.oneDriveScopeStatus)
        assertTrue(f.prefs.readOneDriveSessionSnapshot().complete)
        val captured = ConfigBackupManager.capture(f.prefs, nowMillis = 1L)
        assertEquals("backup-refresh", captured.oneDrive?.refreshToken)
        assertEquals("bob@example.com", captured.oneDrive?.accountEmail)
        assertEquals("Bob", captured.oneDrive?.accountDisplayName)
        assertEquals("KEY_BOB", captured.zotero?.apiKey)
        assertEquals("222", captured.zotero?.userId)
        assertEquals("bob", captured.zotero?.username)
        assertTrue(captured.zotero?.readOnlyVerified == true)
        assertTrue(f.prefs.readImportCredentialSnapshot().complete)
    }

    @Test
    fun applyFailureAfterOnedriveRestoreRollsBackOriginToPreviousLegacyState() {
        val base = InMemoryGeneralPrefsStore()
        val fake = PersistentFakeSecretStore(strings)
        seedOldState(fake, base)
        lateinit var general: TestGeneralPrefsStore
        lateinit var prefs: AppPreferences
        var markerAtHook: String? = null
        var oneDriveMarkerAtHook: String? = null
        var snapshotAtHook: ZoteroIdentitySnapshot? = null
        var captureThrewAtHook = false
        general = TestGeneralPrefsStore(
            base = base,
            failOnPutLongValues = setOf(104_857_600L),
            afterPutString = { key, value ->
                if (key == AppPreferences.KEY_ZOTERO_USERNAME && value == OldAccountState.USERNAME) {
                    markerAtHook = general.getString(AppPreferences.KEY_ZOTERO_IDENTITY_APPLY_PENDING)
                    oneDriveMarkerAtHook =
                        general.getString(AppPreferences.KEY_ONEDRIVE_SESSION_APPLY_PENDING)
                    snapshotAtHook = prefs.readZoteroIdentitySnapshot()
                    captureThrewAtHook = runCatching {
                        ConfigBackupManager.capture(prefs, nowMillis = 1L)
                    }.exceptionOrNull() is ConfigBackupCaptureIncompleteException
                }
            }
        )
        prefs = persistentPrefs(strings, fake, general)
        val payload = fullBackup(
            preferences = PreferencesConfigBackup(cacheLimitBytes = 104_857_600L)
        )

        val error = applyOutcome(prefs, payload)

        assertNotNull("expected the apply to fail, got null", error)
        val failure = error!!
        assertTrue(
            "expected the original IllegalStateException, got ${failure.javaClass.name}: ${failure.message}",
            failure is IllegalStateException
        )
        assertFalse(
            "the original refusal must not be reported as storage lost",
            failure is ConfigBackupStorageLostException
        )

        assertEquals(OldAccountState.API_KEY, prefs.zoteroApiKey)
        assertEquals(OldAccountState.USER_ID, prefs.zoteroUserId)
        assertEquals(OldAccountState.USERNAME, prefs.zoteroUsername)
        assertFalse(prefs.zoteroReadOnlyVerified)
        assertEquals(OldAccountState.ACCESS_TOKEN, prefs.oneDriveAccessToken)
        assertEquals(OldAccountState.REFRESH_TOKEN, prefs.oneDriveRefreshToken)
        assertEquals(OldAccountState.EXPIRES_AT, prefs.oneDriveTokenExpiresAt)
        assertEquals(OldAccountState.EMAIL, prefs.oneDriveAccountEmail)
        assertEquals(OldAccountState.DISPLAY_NAME, prefs.oneDriveAccountDisplayName)
        assertEquals(OldAccountState.CLIENT_ID, prefs.oneDriveClientId)
        assertEquals(OldAccountState.BASE_PATH, prefs.oneDriveBasePath)

        assertEquals(OneDriveScopeStatus.VERIFIED_READ_ONLY, prefs.oneDriveScopeStatus)
        assertEquals(
            OneDriveScopeStatus.VERIFIED_READ_ONLY.persistedValue,
            general.getString(AppPreferences.KEY_ONEDRIVE_SCOPE_STATUS)
        )
        assertNull(fake.peekString(AppPreferences.SECRET_ONEDRIVE_SCOPE_STATUS))
        assertNull(fake.peekString(AppPreferences.SECRET_ONEDRIVE_SESSION_COMMIT_ID))
        assertNull(general.getString(AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID))
        assertNull(general.getString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING))
        assertNull(general.getString(AppPreferences.KEY_ZOTERO_IDENTITY_APPLY_PENDING))
        assertNull(general.getString(AppPreferences.KEY_ONEDRIVE_SESSION_APPLY_PENDING))
        assertTrue(prefs.readOneDriveSessionSnapshot().complete)
        val captured = ConfigBackupManager.capture(prefs, nowMillis = 1L)
        assertEquals(OldAccountState.REFRESH_TOKEN, captured.oneDrive?.refreshToken)
        assertEquals(OldAccountState.EMAIL, captured.oneDrive?.accountEmail)
        assertEquals(OldAccountState.DISPLAY_NAME, captured.oneDrive?.accountDisplayName)
        assertEquals(OldAccountState.API_KEY, captured.zotero?.apiKey)
        assertTrue(prefs.allCredentialWritesPersisted)

        assertEquals("true", markerAtHook)
        assertEquals("true", oneDriveMarkerAtHook)
        val hookSnapshot = snapshotAtHook
        assertNotNull("the rollback hook must have observed a snapshot", hookSnapshot)
        assertFalse("rollback-time snapshot must be incomplete", hookSnapshot!!.complete)
        assertTrue("rollback-time snapshot must report applyPending", hookSnapshot.applyPending)
        assertTrue("capture during rollback must throw", captureThrewAtHook)
        assertEquals(
            listOf(
                "putString:zotero_user_id=111",
                "removeKeys:${AppPreferences.KEY_ZOTERO_IDENTITY_APPLY_PENDING}",
                "removeKeys:${AppPreferences.KEY_ONEDRIVE_SESSION_APPLY_PENDING}"
            ),
            general.writeLog.takeLast(3)
        )
    }

    @Test
    fun applyPendingResidualsQuarantineAndRecoveryClearsThem() {
        // A: a Zotero apply-pending residual sets recovery and fails capture/apply until a commit.
        val fakeA = PersistentFakeSecretStore(strings)
        val baseA = InMemoryGeneralPrefsStore()
        fakeA.seedString(AppPreferences.SECRET_ZOTERO_API_KEY, "OLD_KEY")
        baseA.putString(AppPreferences.KEY_ZOTERO_USER_ID, "111")
        baseA.putString(AppPreferences.KEY_ZOTERO_USERNAME, "old-user")
        baseA.putBoolean(AppPreferences.KEY_ZOTERO_READ_ONLY_VERIFIED, false)
        baseA.putString(AppPreferences.KEY_ZOTERO_IDENTITY_APPLY_PENDING, "true")
        val generalA = TestGeneralPrefsStore(baseA)
        val prefsA = prefsFor(fakeA, generalA)

        assertTrue(prefsA.zoteroIdentityRecoveryRequired)
        assertNull(prefsA.zoteroApiKey)
        val zoteroSnapshotA = prefsA.readZoteroIdentitySnapshot()
        assertFalse(zoteroSnapshotA.complete)
        assertTrue(zoteroSnapshotA.applyPending)
        assertTrue(zoteroSnapshotA.recoveryRequired)
        assertNull(zoteroSnapshotA.apiKey)
        assertEquals("111", zoteroSnapshotA.userId)
        val importSnapshotA = prefsA.readImportCredentialSnapshot()
        assertFalse(importSnapshotA.complete)
        assertEquals("true", importSnapshotA.zoteroIdentityApplyPending)
        assertThrows(ConfigBackupCaptureIncompleteException::class.java) {
            ConfigBackupManager.capture(prefsA, nowMillis = 1L)
        }
        val applyFailure = applyOutcome(prefsA, fullBackup())
        assertTrue(
            "apply CP0 must throw storage-lost, got $applyFailure",
            applyFailure is ConfigBackupStorageLostException
        )
        assertEquals(strings[R.string.settings_backup_import_storage_lost], applyFailure?.message)

        val outcomeA = prefsA.commitZoteroIdentity("NEW", "222", "u", true)

        assertEquals(ZoteroIdentityCommitOutcome.COMMITTED, outcomeA)
        assertFalse(prefsA.zoteroIdentityRecoveryRequired)
        assertEquals("222", prefsA.zoteroUserId)
        assertEquals("u", prefsA.zoteroUsername)
        assertTrue(prefsA.zoteroReadOnlyVerified)
        assertEquals("NEW", prefsA.zoteroApiKey)
        assertNull(generalA.getString(AppPreferences.KEY_ZOTERO_IDENTITY_APPLY_PENDING))
        assertZoteroPendingCleared(generalA)
        assertTrue(prefsA.settingsFlow.value.hasZoteroApiKey)
        assertEquals("••••", prefsA.settingsFlow.value.maskedZoteroApiKey)
        val payloadA = ConfigBackupManager.capture(prefsA, nowMillis = 1L)
        assertEquals("NEW", payloadA.zotero?.apiKey)
        assertEquals("222", payloadA.zotero?.userId)
        assertEquals("u", payloadA.zotero?.username)
        assertTrue(prefsA.readZoteroIdentitySnapshot().complete)
        assertTrue(prefsA.readImportCredentialSnapshot().complete)

        // B: a OneDrive apply-pending residual quarantines the session; the seed masks the
        // account while keeping the material booleans; a PERSISTED commit clears everything.
        val fakeB = PersistentFakeSecretStore(strings)
        val baseB = InMemoryGeneralPrefsStore()
        baseB.putString(AppPreferences.KEY_ONEDRIVE_CLIENT_ID, "client-b")
        baseB.putString(AppPreferences.KEY_ONEDRIVE_BASE_PATH, "Zotero/storage")
        baseB.putString(AppPreferences.KEY_ONEDRIVE_SESSION_APPLY_PENDING, "true")
        seedOneDriveSession(fakeB)
        val generalB = TestGeneralPrefsStore(baseB)
        val prefsB = prefsFor(fakeB, generalB)

        assertTrue(prefsB.oneDriveSessionQuarantined)
        assertEquals(
            OneDriveSessionMaterialState.UNKNOWN,
            prefsB.oneDriveSessionMaterialState()
        )
        assertFalse(prefsB.readOneDriveSessionSnapshot().complete)
        assertFalse(prefsB.readImportCredentialSnapshot().complete)
        assertThrows(ConfigBackupCaptureIncompleteException::class.java) {
            ConfigBackupManager.capture(prefsB, nowMillis = 1L)
        }
        val seed = requireNotNull(prefsB.oneDriveStartupSeedIfCurrent())
        assertEquals(OneDriveAccountInfo(isSignedIn = false), seed.account)
        assertNull(seed.account.displayName)
        assertNull(seed.account.email)
        assertEquals(0L, seed.account.expiresAtMillis)
        assertTrue(seed.hasAccessToken)
        assertTrue(seed.hasRefreshToken)
        assertTrue(seed.hasAnySessionMaterial)
        assertTrue(seed.complete)
        val settingsB0 = prefsB.settingsFlow.value
        assertFalse(settingsB0.hasOneDriveToken)
        assertNull(settingsB0.oneDriveAccountEmail)
        assertNull(settingsB0.oneDriveAccountDisplayName)

        val outcomeB = prefsB.commitOneDriveAuthorization(
            accessToken = "access-b",
            refreshToken = "refresh-b",
            expiresAtMillis = 1_900_000_000_000L,
            scopeStatus = OneDriveScopeStatus.VERIFIED_READ_ONLY,
            accountEmail = "bob@example.com",
            accountDisplayName = "Bob",
            issuerClientId = "client-b"
        )

        assertEquals(SecretBatchCommitOutcome.PERSISTED, outcomeB)
        assertFalse(prefsB.oneDriveSessionQuarantined)
        assertNull(generalB.getString(AppPreferences.KEY_ONEDRIVE_SESSION_APPLY_PENDING))
        assertNull(generalB.getString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING))
        val snapshotB1 = prefsB.readOneDriveSessionSnapshot()
        assertTrue(snapshotB1.complete)
        assertEquals("client-b", snapshotB1.issuerClientId)
        assertEquals("access-b", prefsB.oneDriveAccessToken)
        assertEquals("refresh-b", prefsB.oneDriveRefreshToken)
        val payloadB = ConfigBackupManager.capture(prefsB, nowMillis = 1L)
        assertEquals("refresh-b", payloadB.oneDrive?.refreshToken)
        assertEquals("bob@example.com", payloadB.oneDrive?.accountEmail)
        assertEquals("Bob", payloadB.oneDrive?.accountDisplayName)

        // C1: clearOneDriveSession clears the apply-pending residual and resets quarantine.
        val fakeC1 = PersistentFakeSecretStore(strings)
        val baseC1 = InMemoryGeneralPrefsStore()
        baseC1.putString(AppPreferences.KEY_ONEDRIVE_CLIENT_ID, "client-b")
        baseC1.putString(AppPreferences.KEY_ONEDRIVE_BASE_PATH, "Zotero/storage")
        baseC1.putString(AppPreferences.KEY_ONEDRIVE_SESSION_APPLY_PENDING, "true")
        seedOneDriveSession(fakeC1)
        val generalC1 = TestGeneralPrefsStore(baseC1)
        val prefsC1 = prefsFor(fakeC1, generalC1)
        assertTrue(prefsC1.oneDriveSessionQuarantined)

        prefsC1.clearOneDriveSession()

        assertFalse(prefsC1.oneDriveSessionQuarantined)
        assertNull(generalC1.getString(AppPreferences.KEY_ONEDRIVE_SESSION_APPLY_PENDING))
        assertNull(prefsC1.oneDriveAccessToken)
        assertNull(prefsC1.oneDriveRefreshToken)
        assertNull(prefsC1.oneDriveAccountEmail)
        assertNull(prefsC1.oneDriveAccountDisplayName)
        assertEquals(0L, prefsC1.oneDriveTokenExpiresAt)
        assertEquals(OneDriveScopeStatus.UNVERIFIED, prefsC1.oneDriveScopeStatus)
        assertEquals(OneDriveSessionMaterialState.NONE, prefsC1.oneDriveSessionMaterialState())
        assertTrue(prefsC1.readOneDriveSessionSnapshot().complete)
        assertNotNull(ConfigBackupManager.capture(prefsC1, nowMillis = 1L))

        // C2: clearOneDriveTokens clears the apply-pending residual and resets quarantine.
        val fakeC2 = PersistentFakeSecretStore(strings)
        val baseC2 = InMemoryGeneralPrefsStore()
        baseC2.putString(AppPreferences.KEY_ONEDRIVE_CLIENT_ID, "client-b")
        baseC2.putString(AppPreferences.KEY_ONEDRIVE_BASE_PATH, "Zotero/storage")
        baseC2.putString(AppPreferences.KEY_ONEDRIVE_SESSION_APPLY_PENDING, "true")
        seedOneDriveSession(fakeC2)
        val generalC2 = TestGeneralPrefsStore(baseC2)
        val prefsC2 = prefsFor(fakeC2, generalC2)
        assertTrue(prefsC2.oneDriveSessionQuarantined)

        prefsC2.clearOneDriveTokens()

        assertFalse(prefsC2.oneDriveSessionQuarantined)
        assertNull(generalC2.getString(AppPreferences.KEY_ONEDRIVE_SESSION_APPLY_PENDING))
        assertNull(prefsC2.oneDriveAccessToken)
        assertNull(prefsC2.oneDriveRefreshToken)
        assertNull(prefsC2.oneDriveAccountEmail)
        assertNull(prefsC2.oneDriveAccountDisplayName)
        assertEquals(0L, prefsC2.oneDriveTokenExpiresAt)
        assertEquals(OneDriveScopeStatus.UNVERIFIED, prefsC2.oneDriveScopeStatus)
        assertEquals(OneDriveSessionMaterialState.NONE, prefsC2.oneDriveSessionMaterialState())
        assertTrue(prefsC2.readOneDriveSessionSnapshot().complete)
        assertNotNull(ConfigBackupManager.capture(prefsC2, nowMillis = 1L))

        // C3: clearZoteroCredentials clears the apply-pending residual and resets recovery.
        val fakeC3 = PersistentFakeSecretStore(strings)
        val baseC3 = InMemoryGeneralPrefsStore()
        fakeC3.seedString(AppPreferences.SECRET_ZOTERO_API_KEY, "OLD_KEY")
        baseC3.putString(AppPreferences.KEY_ZOTERO_USER_ID, "111")
        baseC3.putString(AppPreferences.KEY_ZOTERO_USERNAME, "old-user")
        baseC3.putBoolean(AppPreferences.KEY_ZOTERO_READ_ONLY_VERIFIED, false)
        baseC3.putString(AppPreferences.KEY_ZOTERO_IDENTITY_APPLY_PENDING, "true")
        val generalC3 = TestGeneralPrefsStore(baseC3)
        val prefsC3 = prefsFor(fakeC3, generalC3)
        assertTrue(prefsC3.zoteroIdentityRecoveryRequired)

        prefsC3.clearZoteroCredentials()

        assertFalse(prefsC3.zoteroIdentityRecoveryRequired)
        assertNull(generalC3.getString(AppPreferences.KEY_ZOTERO_IDENTITY_APPLY_PENDING))
        assertNull(prefsC3.zoteroApiKey)
        assertNull(prefsC3.zoteroUserId)
        assertNull(prefsC3.zoteroUsername)
        assertFalse(prefsC3.zoteroReadOnlyVerified)
        assertNull(fakeC3.peekString(AppPreferences.SECRET_ZOTERO_API_KEY))
        assertNull(fakeC3.peekString(AppPreferences.SECRET_ZOTERO_IDENTITY_COMMIT_ID))
        assertNull(fakeC3.peekString(AppPreferences.SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT))
        assertZoteroPendingCleared(generalC3)
        assertTrue(prefsC3.readZoteroIdentitySnapshot().complete)
        assertNotNull(ConfigBackupManager.capture(prefsC3, nowMillis = 1L))
    }
}
