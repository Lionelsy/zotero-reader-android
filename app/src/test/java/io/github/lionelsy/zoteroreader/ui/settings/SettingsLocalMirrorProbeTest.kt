package io.github.lionelsy.zoteroreader.ui.settings

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorStatus
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behaviour tests for the Settings local-folder probe seam: a blank path is disabled without
 * touching the filesystem, a configured path starts in the checking state and probes on the
 * injected IO dispatcher, failures propagate instead of claiming connected, and the checking
 * copy has its own neutral banner.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SettingsLocalMirrorProbeTest {

    private val strings = ResourceFileAppStrings()

    @Test
    fun blankPathStartsDisabledAndNeverProbes() = runTest {
        assertEquals(LocalMirrorStatus.Disabled, localMirrorInitialStatus(""))
        assertEquals(LocalMirrorStatus.Disabled, localMirrorInitialStatus("   "))

        var probes = 0
        val status = loadLocalMirrorStatus(
            localMirrorPath = "  ",
            ioDispatcher = StandardTestDispatcher(testScheduler),
            probe = {
                probes++
                LocalMirrorStatus.SafAccessible("unexpected")
            }
        )
        assertEquals(LocalMirrorStatus.Disabled, status)
        assertEquals("a blank path must not touch the filesystem", 0, probes)
    }

    @Test
    fun configuredPathStartsCheckingAndProbesOnTheInjectedIoDispatcher() = runTest {
        val path = "content://com.android.externalstorage.documents/tree/primary%3AZotero"
        assertEquals(LocalMirrorStatus.Checking, localMirrorInitialStatus(path))

        val dispatcher = StandardTestDispatcher(testScheduler)
        var probes = 0
        var probedPath: String? = null
        var result: LocalMirrorStatus? = null
        val job = launch(dispatcher) {
            result = loadLocalMirrorStatus(
                localMirrorPath = path,
                ioDispatcher = dispatcher,
                probe = { resolvedPath ->
                    probes++
                    probedPath = resolvedPath
                    LocalMirrorStatus.SafAccessible("内部存储/Zotero")
                }
            )
        }
        assertFalse("the probe must not run before the dispatcher advances", probes > 0)
        assertNull(result)

        advanceUntilIdle()
        assertTrue(job.isCompleted)
        assertEquals(1, probes)
        assertEquals(path, probedPath)
        assertEquals(LocalMirrorStatus.SafAccessible("内部存储/Zotero"), result)
    }

    @Test
    fun probeFailurePropagatesInsteadOfClaimingConnected() = runTest {
        val path = "/storage/emulated/0/Zotero/storage"
        val dispatcher = StandardTestDispatcher(testScheduler)
        val failure = IllegalStateException("filesystem probe failed")
        var caught: Throwable? = null
        var probes = 0

        val job = launch(dispatcher) {
            try {
                loadLocalMirrorStatus(
                    localMirrorPath = path,
                    ioDispatcher = dispatcher,
                    probe = {
                        probes++
                        throw failure
                    }
                )
            } catch (error: Throwable) {
                caught = error
            }
        }
        advanceUntilIdle()
        assertTrue(job.isCompleted)
        assertEquals(1, probes)
        assertEquals(
            "a failed probe must propagate the same exception type rather than report a folder state",
            failure.javaClass,
            caught?.javaClass
        )
        assertEquals(failure.message, caught?.message)
    }

    @Test
    fun checkingStateHasDedicatedCopyAndNeverClaimsConnected() {
        val checking = localMirrorBanner(LocalMirrorStatus.Checking)
        assertEquals(R.string.settings_local_folder_checking, checking?.messageResId)
        assertNull(checking?.formatArg)
        assertEquals(LocalMirrorBannerTone.NEUTRAL, checking?.tone)
        assertEquals("正在检查文件夹权限…", strings[R.string.settings_local_folder_checking])
        assertTrue(
            "the checking banner must not reuse the authorized copy",
            checking?.messageResId != R.string.settings_local_folder_authorized
        )

        val revoked = localMirrorBanner(LocalMirrorStatus.SafPermissionRevoked("内部存储/Zotero"))
        assertEquals(R.string.settings_local_folder_permission_revoked, revoked?.messageResId)
        assertEquals(LocalMirrorBannerTone.WARNING, revoked?.tone)

        val disabled = localMirrorBanner(LocalMirrorStatus.Disabled)
        assertNull(disabled)
    }
}
