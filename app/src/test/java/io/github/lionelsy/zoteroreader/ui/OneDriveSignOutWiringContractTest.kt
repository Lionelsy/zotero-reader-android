package io.github.lionelsy.zoteroreader.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-level wiring test for the sign-out of OneDrive in Settings.
 *
 * The notice is [signOutOneDriveFromSettings] and is tested in `OneDriveSignOutNoticeTest`.
 * `MainViewModel` cannot be built on the plain JVM (see `ClearAllDataFlowTest`), so what is pinned
 * here by reading the source is that the Settings button hands its sign-out to that function and to
 * nothing else. A plain `signOut()` in its place would end the session without making sure it
 * cannot be read back, and no JVM test would notice. The rest of the button's behaviour can only be
 * verified on a device.
 */
class OneDriveSignOutWiringContractTest {

    @Test
    fun theSettingsSignOutIsReportedFromItsOwnOutcome() {
        val file = File("src/main/java/io/github/lionelsy/zoteroreader/ui/MainViewModel.kt")
        assertTrue("missing source file: ${file.absolutePath}", file.exists())
        val viewModel = file.readText().replace("\r\n", "\n")
        val start = viewModel.indexOf("    fun signOutOneDrive() {")
        assertTrue("missing source marker: fun signOutOneDrive()", start >= 0)
        val end = viewModel.indexOf("\n    }\n", start)
        assertTrue("missing end of signOutOneDrive()", end > start)
        val body = viewModel.substring(start, end)

        assertTrue(
            "the sign-out must go through the function that asks for the removal for good, and its notice must be queued",
            body.contains("snackbarQueue.enqueue(signOutOneDriveFromSettings(deps.oneDriveAuth, deps.strings))")
        )
        assertFalse(
            "a plain signOut() here would let the deleted session come back without a word",
            body.contains(".signOut()")
        )
    }
}
