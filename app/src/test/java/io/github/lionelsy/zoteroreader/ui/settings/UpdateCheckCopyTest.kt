package io.github.lionelsy.zoteroreader.ui.settings

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.domain.AppUpdateCheckFailure
import io.github.lionelsy.zoteroreader.domain.AppUpdateCheckResult
import io.github.lionelsy.zoteroreader.domain.AppVersion
import io.github.lionelsy.zoteroreader.ui.MainViewModel
import io.github.lionelsy.zoteroreader.ui.UpdateCheckUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wording of the "Version and updates" card (H-48), pinned at the resource layer in both
 * languages, and the two small decisions made around it: which page the second button opens, and
 * how a check result becomes what the card shows.
 */
class UpdateCheckCopyTest {

    private val chinese = ResourceFileAppStrings()
    private val english = EnglishTestStrings()

    private val releases = "https://github.com/Lionelsy/zotero-reader-android/releases/"

    @Test
    fun nothingIsSaidBeforeACheckHasRun() {
        assertNull(UpdateCheckCopy.status(UpdateCheckUiState.Idle, chinese))
        assertNull(UpdateCheckCopy.status(UpdateCheckUiState.Idle, english))
    }

    @Test
    fun theCardStatesReadAsSentences_inBothLanguages() {
        assertEquals("正在检查更新…", UpdateCheckCopy.status(UpdateCheckUiState.Checking, chinese))
        assertEquals("Checking for updates…", UpdateCheckCopy.status(UpdateCheckUiState.Checking, english))

        val upToDate = UpdateCheckUiState.UpToDate("1.0.1")
        assertEquals("已是最新版本（1.0.1）。", UpdateCheckCopy.status(upToDate, chinese))
        assertEquals("You are on the latest version (1.0.1).", UpdateCheckCopy.status(upToDate, english))

        val available = UpdateCheckUiState.Available("1.0.2", releases + "tag/v1.0.2")
        val chineseAvailable = UpdateCheckCopy.status(available, chinese)!!
        val englishAvailable = UpdateCheckCopy.status(available, english)!!
        assertTrue(chineseAvailable, chineseAvailable.startsWith("有新版本 1.0.2。"))
        assertTrue(englishAvailable, englishAvailable.startsWith("Version 1.0.2 is available."))
        // The page address is for the button, not for reading.
        assertFalse(chineseAvailable.contains("https://"))
        assertFalse(englishAvailable.contains("https://"))
    }

    @Test
    fun everyFailureHasItsOwnSentence_andTheDetailIsAllItAdds() {
        val sentences = AppUpdateCheckFailure.values().associateWith { reason ->
            UpdateCheckCopy.status(UpdateCheckUiState.Failed(reason, "HTTP 418"), chinese)!!
        }

        assertEquals(AppUpdateCheckFailure.values().size, sentences.values.toSet().size)
        sentences.values.forEach { assertTrue(it, it.isNotBlank() && it.endsWith("。")) }

        // Four failures carry the fixed detail; "nothing published yet" has nothing to add.
        AppUpdateCheckFailure.values().filter { it != AppUpdateCheckFailure.NO_RELEASE }.forEach { reason ->
            assertTrue("$reason: ${sentences.getValue(reason)}", sentences.getValue(reason).contains("HTTP 418"))
        }
        assertFalse(sentences.getValue(AppUpdateCheckFailure.NO_RELEASE).contains("HTTP"))
        assertFalse(sentences.getValue(AppUpdateCheckFailure.NO_RELEASE).contains("（"))

        // The same in English: the detail is passed through, never translated or reworded.
        val offlineEnglish = UpdateCheckCopy.status(
            UpdateCheckUiState.Failed(AppUpdateCheckFailure.OFFLINE, "UnknownHostException"),
            english
        )
        assertTrue(offlineEnglish!!.contains("UnknownHostException"))
        assertTrue(offlineEnglish.contains("Could not reach GitHub"))
    }

    @Test
    fun theCardNeverSaysAnAddressItWasNotGiven() {
        // Whatever a failure text would want to show, only the two arguments of the state go in.
        val failed = UpdateCheckUiState.Failed(AppUpdateCheckFailure.UNEXPECTED, "unrecognised tag")
        val text = UpdateCheckCopy.status(failed, chinese)!!
        assertEquals(ResourceFileAppStrings().format(R.string.settings_update_state_failed_unexpected, "unrecognised tag"), text)
    }

    @Test
    fun theSecondButtonOpensTheFoundRelease_andOtherwiseTheListOfReleases() {
        val found = releases + "tag/v1.0.2"
        assertEquals(found, UpdateCheckCopy.targetPage(UpdateCheckUiState.Available("1.0.2", found), releases))
        assertEquals(releases, UpdateCheckCopy.targetPage(UpdateCheckUiState.UpToDate("1.0.1"), releases))
        assertEquals(releases, UpdateCheckCopy.targetPage(UpdateCheckUiState.Failed(AppUpdateCheckFailure.OFFLINE, "x"), releases))
        assertEquals(releases, UpdateCheckCopy.targetPage(UpdateCheckUiState.Checking, releases))
        // A host that wired no page gets an empty target, which disables the button.
        assertEquals("", UpdateCheckCopy.targetPage(UpdateCheckUiState.Idle, ""))
    }

    @Test
    fun aCheckResultReachesTheCardWithTheVersionInCanonicalText() {
        val available = MainViewModel.toUpdateCheckUiState(
            AppUpdateCheckResult.Available(AppVersion(1, 0, 2), releases + "tag/v1.0.2")
        )
        assertEquals(UpdateCheckUiState.Available("1.0.2", releases + "tag/v1.0.2"), available)

        // Someone on a release candidate is told which stable release is the newest, in its own text.
        val onReleaseCandidate = MainViewModel.toUpdateCheckUiState(
            AppUpdateCheckResult.UpToDate(AppVersion(1, 0, 1))
        )
        assertEquals(UpdateCheckUiState.UpToDate("1.0.1"), onReleaseCandidate)

        assertEquals(
            UpdateCheckUiState.Failed(AppUpdateCheckFailure.RATE_LIMITED, "HTTP 403"),
            MainViewModel.toUpdateCheckUiState(AppUpdateCheckResult.Failed(AppUpdateCheckFailure.RATE_LIMITED, "HTTP 403"))
        )
    }
}
