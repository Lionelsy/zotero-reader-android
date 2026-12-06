package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure tests for the local-folder "connected" decision.
 *
 * The behaviour under test is exactly the one that used to be wrong: `updateLocalMirrorPath`
 * persisted the picked path and said "已连接" even when `takePersistableUriPermission` threw. The
 * decision now takes the *probed* status, so a failed/revoked grant can only be rejected.
 */
class LocalMirrorGrantPolicyTest {

    private val strings = ResourceFileAppStrings()

    @Test
    fun readableSafTreeIsConnected() {
        val outcome = decideLocalMirrorUpdate(
            requestedPath = "content://com.android.externalstorage.documents/tree/primary%3AZotero",
            resolvedStatus = LocalMirrorStatus.SafAccessible("内部存储/Zotero"),
            strings = strings
        )
        assertTrue(outcome is LocalMirrorUpdateOutcome.Connected)
        assertEquals("内部存储/Zotero", (outcome as LocalMirrorUpdateOutcome.Connected).displayLabel)
    }

    @Test
    fun readableDirectDirectoryIsConnected() {
        val outcome = decideLocalMirrorUpdate(
            requestedPath = "/storage/emulated/0/Zotero/storage",
            resolvedStatus = LocalMirrorStatus.DirectAccessible("/storage/emulated/0/Zotero/storage"),
            strings = strings
        )
        assertTrue(outcome is LocalMirrorUpdateOutcome.Connected)
    }

    @Test
    fun failedTakePersistableUriPermissionIsRejected_andNeverClaimsConnected() {
        // The OS reports the revoked grant even though the picker returned a URI.
        val outcome = decideLocalMirrorUpdate(
            requestedPath = "content://com.android.externalstorage.documents/tree/primary%3AZotero",
            resolvedStatus = LocalMirrorStatus.SafPermissionRevoked("内部存储/Zotero"),
            strings = strings
        )
        assertTrue("a revoked grant must not be persisted", outcome is LocalMirrorUpdateOutcome.Rejected)
        val rejected = outcome as LocalMirrorUpdateOutcome.Rejected
        assertEquals(
            strings.format(
                R.string.data_onedrive_file_mirror_grant_missing,
                "内部存储/Zotero"
            ),
            rejected.message
        )
    }

    @Test
    fun unreadableDirectDirectoryIsRejected() {
        val outcome = decideLocalMirrorUpdate(
            requestedPath = "/storage/emulated/0/Zotero/storage",
            resolvedStatus = LocalMirrorStatus.DirectUnreadable("/storage/emulated/0/Zotero/storage"),
            strings = strings
        )
        assertTrue(outcome is LocalMirrorUpdateOutcome.Rejected)
        assertEquals(
            strings.format(
                R.string.data_onedrive_file_mirror_direct_unreadable,
                "/storage/emulated/0/Zotero/storage"
            ),
            (outcome as LocalMirrorUpdateOutcome.Rejected).message
        )
    }

    @Test
    fun probeStillRunningIsRejectedInsteadOfAssumingSuccess() {
        val outcome = decideLocalMirrorUpdate(
            requestedPath = "content://tree",
            resolvedStatus = LocalMirrorStatus.Checking,
            strings = strings
        )
        assertTrue(outcome is LocalMirrorUpdateOutcome.Rejected)
        assertEquals(
            strings[R.string.data_onedrive_file_mirror_checking],
            (outcome as LocalMirrorUpdateOutcome.Rejected).message
        )
    }

    @Test
    fun blankPathDisconnects() {
        assertEquals(
            LocalMirrorUpdateOutcome.Disabled,
            decideLocalMirrorUpdate("   ", LocalMirrorStatus.Disabled, strings)
        )
    }

    @Test
    fun onlyProbedAccessibleStatusesCountAsUsableSources() {
        assertTrue(LocalMirrorStatus.SafAccessible("x").isAccessible)
        assertTrue(LocalMirrorStatus.DirectAccessible("/x").isAccessible)
        assertFalse(LocalMirrorStatus.SafPermissionRevoked("x").isAccessible)
        assertFalse(LocalMirrorStatus.SafUnavailable("x").isAccessible)
        assertFalse(LocalMirrorStatus.DirectUnreadable("/x").isAccessible)
        assertFalse(LocalMirrorStatus.Checking.isAccessible)
        assertFalse(LocalMirrorStatus.Disabled.isAccessible)
    }
}
