package io.github.lionelsy.zoteroreader

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Wiring guard for keeping the OAuth secret-store work off the Android main thread and inside the
 * writer/lifecycle boundary.
 *
 * Whether a click handler or a redirect activity actually blocks the main looper, whether a
 * clear-all joins an in-flight authorize build before wiping, and whether destroying the transient
 * redirect Activity cancels a callback can only be observed on a real device; these source scans
 * guard the wiring that the Settings sign-in launch, the sign-in intent build's writer/gate
 * registration, the sign-in attempt marker writes, the pasted-callback hand-off and the exported
 * redirect activity's application-scoped encrypted-store checks rely on. The on-device counterpart
 * is the instrumentation suite.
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
            "building the authorize intent must be registered as a clearable writer",
            asyncBuilder.contains("launchClearableWriter(")
        )
        assertTrue(
            "the clear generation must be captured before the write starts",
            asyncBuilder.contains("val startedEpoch = libraryEpoch()")
        )
        assertTrue(
            "building the authorize intent must dispatch to Dispatchers.IO",
            asyncBuilder.contains("withContext(Dispatchers.IO)")
        )
        listOf(
            "buildOneDriveSignInIntent(clientId, startedEpoch)",
            "signInIntentBlockedFailure(startedEpoch)"
        ).forEach { token ->
            assertOccursAfter(asyncBuilder, "withContext(Dispatchers.IO)", token)
        }

        val syncBuilder = functionBlock(viewModel, "private fun buildOneDriveSignInIntent(")
        val firstGateCheck = syncBuilder.indexOf("signInIntentBlockedFailure(startedEpoch)")
        val authWrite = syncBuilder.indexOf("oneDriveAuth.")
        val lastGateCheck = syncBuilder.lastIndexOf("signInIntentBlockedFailure(startedEpoch)")
        assertFalse(
            "authorize builder must not write Client ID outside auth",
            syncBuilder.contains("prefs.oneDriveClientId")
        )
        assertTrue(
            "gate before auth write",
            firstGateCheck in 0 until authWrite
        )
        assertTrue(
            "the authorize builder must write credentials through the auth manager",
            authWrite >= 0
        )
        assertTrue(
            "gate re-check after auth write",
            lastGateCheck > authWrite
        )
        val blockedFailure = functionBlock(viewModel, "private fun signInIntentBlockedFailure(")
        assertTrue(
            "the post-write check must ask the shared write gate",
            blockedFailure.contains("writeBlockReason()")
        )
        assertTrue(
            "the post-write check must reject a stale clear/account generation",
            blockedFailure.contains("isStaleClearEpoch(startedEpoch)")
        )
        assertTrue(
            "the config-import gate must treat a sign-in intent build in flight as pending",
            Regex(
                """oneDriveSignInBuilding\s*=\s*oneDriveSignInIntentInFlight\.get\(\)"""
            ).containsMatchIn(viewModel)
        )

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

        val cancelSignIn = functionBlock(viewModel, "fun cancelOneDriveSignIn(")
        assertTrue(
            "cancel must freeze the pending attempt through the helper entry point",
            cancelSignIn.contains("OneDriveSignInCancel.begin(")
        )
        assertTrue(
            "cancel must clear the redirect-window marker through the off-main helper",
            cancelSignIn.contains("writeOneDriveSignInAttemptAt(")
        )
        assertTrue(
            "cancel must launch in viewModelScope",
            cancelSignIn.contains("scope = viewModelScope")
        )
        assertFalse(
            "cancel must not call the auth cancel directly",
            cancelSignIn.contains("cancelPendingOAuthSession(")
        )
        assertFalse(
            "cancel must not assign the attempt marker directly",
            cancelSignIn.contains("prefs.oneDriveSignInAttemptAt")
        )
        assertFalse(
            "cancel must not launch its own coroutine",
            cancelSignIn.contains("viewModelScope.launch")
        )
    }

    @Test
    fun oauthRedirectActivityEvaluatesEncryptedStoreChecksOnIo() {
        val mainActivity = sourceAt("java/io/github/lionelsy/zoteroreader/MainActivity.kt")
        val processIntent = functionBlock(mainActivity, "fun processIntent(")
        assertFalse(
            "the redirect work must not be bound to the Activity lifecycle, which is destroyed on rotation or noHistory",
            mainActivity.contains("lifecycleScope")
        )
        assertTrue(
            "the redirect work must run in the application scope so Activity destruction cannot cancel it",
            processIntent.contains("app.launchOAuthRedirectWork")
        )
        val app = sourceAt("java/io/github/lionelsy/zoteroreader/ZoteroOdApp.kt")
        val redirectLauncher = functionBlock(app, "fun launchOAuthRedirectWork(")
        assertTrue(
            "the redirect work runner must launch in the application scope",
            redirectLauncher.contains("applicationScope.launch")
        )
        assertTrue(
            "a recreated redirect Activity must detect still-running application-scope work",
            mainActivity.contains("isOAuthRedirectWorkActive()")
        )
        assertTrue(
            "the application must report the redirect job's active state",
            app.contains("oauthRedirectJob?.isActive == true")
        )
        assertTrue(
            "the redirect Activity must only finish while it is still alive",
            mainActivity.contains("if (!isDestroyed) finish()")
        )
        val returnToMainActivity = functionBlock(mainActivity, "fun returnToMainActivity(")
        assertTrue(
            "returning to MainActivity must not depend on a live Activity context",
            returnToMainActivity.contains("applicationContext")
        )
        assertTrue(
            "the MainActivity intent must be started with the chosen context",
            returnToMainActivity.contains("context.startActivity(launchIntent)")
        )
        val manifest = sourceAt("AndroidManifest.xml")
        val redirectActivity = Regex(
            """<activity\s+android:name="\.OAuthRedirectActivity"[\s\S]*?>"""
        ).find(manifest)?.value
        assertTrue(
            "orientation/size changes must not destroy the redirect Activity mid-callback",
            redirectActivity?.contains(
                """android:configChanges="orientation|screenSize|screenLayout|smallestScreenSize|keyboardHidden""""
            ) == true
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
