package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.domain.AppUpdateCheckFailure
import io.github.lionelsy.zoteroreader.domain.AppUpdateCheckResult
import io.github.lionelsy.zoteroreader.domain.AppVersion
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The manual update check keeps its last result for the lifetime of the holding ViewModel: a new
 * collector (Settings reopened or an Activity rebuilt) reads the finished result immediately, and
 * a second tap is ignored while a check runs.
 */
class UpdateCheckStateHolderTest {

    @Test
    fun aNewHolderStartsIdle() {
        assertEquals(UpdateCheckUiState.Idle, UpdateCheckStateHolder().updateCheck.value)
    }

    @Test
    fun tryStartMovesToCheckingAndRejectsASecondCheckWhileChecking() {
        val holder = UpdateCheckStateHolder()

        assertTrue(holder.tryStart())
        assertEquals(UpdateCheckUiState.Checking, holder.updateCheck.value)
        assertFalse(holder.tryStart())
        assertEquals(UpdateCheckUiState.Checking, holder.updateCheck.value)
    }

    @Test
    fun completeKeepsTheResultForANewCollectorAfterTheCheckFinishes() = runBlocking {
        val holder = UpdateCheckStateHolder()
        val releaseUrl = "https://github.com/Lionelsy/zotero-reader-android/releases/tag/v1.0.2"

        assertTrue(holder.tryStart())
        holder.complete(AppUpdateCheckResult.Available(AppVersion(1, 0, 2), releaseUrl))

        assertEquals(
            UpdateCheckUiState.Available("1.0.2", releaseUrl),
            holder.updateCheck.first()
        )
        // Re-collecting after Settings reopened still sees the finished result, not Idle.
        assertEquals(UpdateCheckUiState.Available("1.0.2", releaseUrl), holder.updateCheck.value)
        assertTrue("a finished check can run again", holder.tryStart())
        holder.complete(AppUpdateCheckResult.UpToDate(AppVersion(1, 0, 1)))
        assertEquals(UpdateCheckUiState.UpToDate("1.0.1"), holder.updateCheck.first())
    }

    @Test
    fun completeMapsEveryResultShapeThroughTheCardState() {
        val holder = UpdateCheckStateHolder()

        holder.complete(AppUpdateCheckResult.UpToDate(AppVersion(1, 0, 1)))
        assertEquals(UpdateCheckUiState.UpToDate("1.0.1"), holder.updateCheck.value)

        holder.complete(
            AppUpdateCheckResult.Failed(AppUpdateCheckFailure.RATE_LIMITED, "HTTP 403")
        )
        assertEquals(
            UpdateCheckUiState.Failed(AppUpdateCheckFailure.RATE_LIMITED, "HTTP 403"),
            holder.updateCheck.value
        )
    }

    @Test
    fun failUnexpectedReplacesCheckingWithTheUnexpectedFailure() {
        val holder = UpdateCheckStateHolder()

        assertTrue(holder.tryStart())
        holder.failUnexpected("IllegalStateException")

        assertEquals(
            UpdateCheckUiState.Failed(AppUpdateCheckFailure.UNEXPECTED, "IllegalStateException"),
            holder.updateCheck.value
        )
        assertTrue(holder.tryStart())
    }
}
