package io.github.lionelsy.zoteroreader

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Wiring guard for keeping the OAuth secret-store work off the Android main thread.
 *
 * Whether a click handler or a redirect activity actually blocks the main looper can only be
 * observed on a real device; this source scan guards the wiring that the Settings sign-in launch,
 * the sign-in attempt marker writes, the pasted-callback hand-off and the exported redirect
 * activity's encrypted-store pre-checks all run through `Dispatchers.IO`. The on-device
 * counterpart is the instrumentation suite.
 */
class OneDriveSecretIoOffMainThreadContractTest {

    private val mainRoot: File = file("src/main", "app/src/main")

    private fun file(vararg candidates: String): File =
        candidates.map(::File).firstOrNull { it.exists() }
            ?: throw AssertionError(
                "none of ${candidates.toList()} exists from ${File(".").absolutePath}"
            )

    private fun sourceAt(relativePath: String): String {
        val file = File(mainRoot, relativePath)
        assertTrue("missing ${file.path}", file.isFile)
        return file.readText()
    }

    private fun functionBlock(source: String, signature: String): String {
        val start = source.indexOf(signature)
        assertTrue("source must contain $signature", start >= 0)
        val open = source.indexOf('{', start + signature.length)
        assertTrue("missing body for $signature", open >= 0)
        var depth = 0
        for (index in open until source.length) {
            when (source[index]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return source.substring(open, index + 1)
                }
            }
        }
        fail("unterminated body for $signature")
        error("unreachable")
    }

    private fun assertOccursAfter(
        block: String,
        anchor: String,
        token: String
    ) {
        val anchorAt = block.indexOf(anchor)
        val tokenAt = block.indexOf(token)
        assertTrue("block must contain $anchor", anchorAt >= 0)
        assertTrue("block must contain $token", tokenAt >= 0)
        assertTrue("$token must appear after $anchor", tokenAt > anchorAt)
    }

    @Test
    fun settingsSignInAndAttemptBookkeepingRunThroughTheIoWrappers() {
        val mainScreen = sourceAt(
            "java/io/github/lionelsy/zoteroreader/ui/MainScreen.kt"
        )
        assertTrue(
            "launchOneDriveSignIn must use the ViewModel's async intent builder",
            mainScreen.contains("buildOneDriveSignInIntentAsync(clientId)")
        )
        assertFalse(
            "the click handler must not call the synchronous intent builder",
            Regex("""\.buildOneDriveSignInIntent\(""").containsMatchIn(mainScreen)
        )

        val viewModel = sourceAt(
            "java/io/github/lionelsy/zoteroreader/ui/MainViewModel.kt"
        )
        val asyncBuilder = functionBlock(viewModel, "fun buildOneDriveSignInIntentAsync(")
        assertTrue(
            "building the authorize intent must dispatch to Dispatchers.IO",
            asyncBuilder.contains("withContext(Dispatchers.IO)")
        )
        assertTrue(
            "the IO block must build the intent",
            asyncBuilder.contains("buildOneDriveSignInIntent(clientId)")
        )
        assertOccursAfter(asyncBuilder, "withContext(Dispatchers.IO)", "buildOneDriveSignInIntent(clientId)")

        assertEquals(
            "the sign-in attempt marker must be written in exactly one place",
            1,
            Regex("""prefs\.oneDriveSignInAttemptAt\s*=""").findAll(viewModel).count()
        )
        val attemptWriter = functionBlock(viewModel, "fun writeOneDriveSignInAttemptAt(")
        assertTrue(
            "the marker write must run on Dispatchers.IO",
            attemptWriter.contains("withContext(Dispatchers.IO)")
        )
        assertOccursAfter(attemptWriter, "withContext(Dispatchers.IO)", "prefs.oneDriveSignInAttemptAt = value")
        assertTrue(
            "the marker write must refresh the cached snapshot summary",
            attemptWriter.contains("publishSnapshotAfterBookkeeping()")
        )

        val authorizeLaunched = functionBlock(viewModel, "fun onOneDriveAuthorizeLaunched(")
        assertTrue(
            "the authorize launch must write the marker through the off-main helper",
            authorizeLaunched.contains("writeOneDriveSignInAttemptAt(")
        )
        assertFalse(
            "the authorize launch must not assign the marker directly",
            authorizeLaunched.contains("prefs.oneDriveSignInAttemptAt")
        )

        val pasted = functionBlock(viewModel, "fun completeOneDriveSignInFromPastedUrl(")
        assertOccursAfter(
            pasted,
            "withContext(Dispatchers.IO)",
            "application.handlePastedOAuthCallback(raw)"
        )
        assertTrue(
            "the pasted callback snackbars must still be emitted from the ViewModel coroutine",
            pasted.contains("OAuthPasteResult.Busy")
        )
    }

    @Test
    fun oauthRedirectActivityEvaluatesEncryptedStoreChecksOnIo() {
        val mainActivity = sourceAt("java/io/github/lionelsy/zoteroreader/MainActivity.kt")
        val processIntent = functionBlock(mainActivity, "fun processIntent(")
        assertTrue(
            "the redirect activity must evaluate the intent in a lifecycle coroutine",
            processIntent.contains("lifecycleScope.launch")
        )
        assertTrue(
            "the encrypted-store checks must dispatch to Dispatchers.IO",
            processIntent.contains("withContext(Dispatchers.IO)")
        )
        listOf(
            "oauthCallbackRejection(uri)",
            "hasActiveOAuthSession()",
            "app.prefs.oneDriveSignInAttemptAt",
            "app.handleOAuthCallback(uri)"
        ).forEach { token ->
            assertOccursAfter(processIntent, "withContext(Dispatchers.IO)", token)
        }
        assertTrue(
            "the redirect decision must stay in the pure helper",
            processIntent.contains("resolveOAuthRedirectOutcome(")
        )
        assertEquals(
            "the attempt marker must only be read in the IO evaluation",
            1,
            Regex("""app\.prefs\.oneDriveSignInAttemptAt""").findAll(mainActivity).count()
        )
    }
}
