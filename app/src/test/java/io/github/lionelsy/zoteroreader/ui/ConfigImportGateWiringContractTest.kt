package io.github.lionelsy.zoteroreader.ui

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Wiring guard for the secure-storage entry gate of [MainViewModel.configImportBlockReason].
 *
 * Whether the ViewModel passes the real credential-persistability predicate, lazily and only once,
 * and keeps both import entry points behind that one gate cannot be verified as a JVM behaviour
 * test: `MainViewModel` needs the Android framework, Room and a bound dependency graph, so it
 * cannot be built on the plain JVM. Following the existing `AccountSwitchHandoverWiringContractTest`
 * pattern, this contract test reads the comment-stripped text of `MainViewModel.kt` and pins that
 * wiring. It is the only exception to the behaviour-only rule, granted by WAVE1-CONTRACT-v2
 * §0.2(10)/§5.2.3 W01. No instrumentation test covers this path, so after changing the wiring
 * check on a device that configuration import is refused while secure storage is unavailable and
 * accepted once it is healthy.
 */
class ConfigImportGateWiringContractTest {

    private fun mainRoot(): File =
        listOf(File("src/main"), File("app/src/main")).firstOrNull { it.exists() }
            ?: throw AssertionError(
                "none of [src/main, app/src/main] exists from ${File(".").absolutePath}"
            )

    private fun sourceAt(relativePath: String): String {
        val file = File(mainRoot(), relativePath)
        assertTrue("missing ${file.path}", file.isFile)
        return file.readText()
    }

    /**
     * The source of one function from its signature through the closing brace of its body. Only
     * used for braced functions whose signatures do not contain braces.
     */
    private fun functionBlock(source: String, signature: String): String {
        val start = source.indexOf(signature)
        assertTrue("source must contain $signature", start >= 0)
        val open = source.indexOf('{', start + signature.length)
        assertTrue("missing body for $signature", open >= 0)
        return braceBlock(source, open)
    }

    /**
     * The source of an expression-bodied function that delegates to one call, from [signature]
     * through the closing parenthesis of the call. Needed because
     * `configImportBlockReason(): String? = ConfigImportGate.blockReason(...)` has no braced body,
     * and the trailing lambda of the new argument `{ prefs.canPersistCredentials }` would capture
     * [functionBlock]'s first-brace search.
     */
    private fun callBlock(source: String, signature: String): String {
        val start = source.indexOf(signature)
        assertTrue("source must contain $signature", start >= 0)
        val open = source.indexOf('(', start + signature.length)
        assertTrue("missing call for $signature", open >= 0)
        var depth = 0
        for (index in open until source.length) {
            when (source[index]) {
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) return source.substring(start, index + 1)
                }
            }
        }
        fail("unterminated call starting at index $open")
        error("unreachable")
    }

    private fun braceBlock(source: String, open: Int): String {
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
        fail("unterminated block starting at index $open")
        error("unreachable")
    }

    @Test
    fun mainViewModelPassesTheRealPersistabilityPredicateLazily_andKeepsBothCallSites() {
        val source = stripComments(
            sourceAt("java/io/github/lionelsy/zoteroreader/ui/MainViewModel.kt")
        )

        val reasonBlock = callBlock(source, "fun configImportBlockReason()")
        assertTrue(
            "configImportBlockReason must call ConfigImportGate.blockReason(...); block=$reasonBlock",
            reasonBlock.contains("ConfigImportGate.blockReason(")
        )
        assertTrue(
            "configImportBlockReason must pass the real write-time predicate " +
                "`credentialsPersistable = { prefs.canPersistCredentials }`, so the entry gate " +
                "matches the per-key rollback predicate; block=$reasonBlock",
            reasonBlock.contains("credentialsPersistable = { prefs.canPersistCredentials }")
        )
        assertTrue(
            "configImportBlockReason must keep oneDriveSignInBuilding = " +
                "oneDriveSignInIntentInFlight.get(); block=$reasonBlock",
            reasonBlock.contains("oneDriveSignInBuilding = oneDriveSignInIntentInFlight.get()")
        )
        assertFalse(
            "configImportBlockReason must not hard-code credentialsPersistable = { true }; " +
                "block=$reasonBlock",
            reasonBlock.contains("credentialsPersistable = { true }")
        )
        assertFalse(
            "configImportBlockReason must not read deps.prefs for the predicate; the bound prefs " +
                "getter keeps deferred startup and bound preferences in agreement; block=$reasonBlock",
            reasonBlock.contains("deps.prefs")
        )

        val gateCalls = source.split("ConfigImportGate.blockReason(").size - 1
        assertEquals(
            "MainViewModel must have exactly one ConfigImportGate.blockReason call, inside " +
                "configImportBlockReason, so both import entry points share one gate; calls=$gateCalls",
            1,
            gateCalls
        )

        val inspectBody = functionBlock(source, "fun inspectConfigBackup(")
        val inspectStart = inspectBody.trim().removePrefix("{").trimStart()
        assertTrue(
            "inspectConfigBackup must check configImportBlockReason()?.let as its first statement " +
                "so an import is refused before anything is decrypted; body=$inspectBody",
            inspectStart.startsWith("configImportBlockReason()?.let")
        )
        val inspectGateAt = inspectBody.indexOf("configImportBlockReason()?.let")
        val inspectFlowAt = inspectBody.indexOf("configBackupImportFlow().inspect")
        assertTrue(
            "inspectConfigBackup must keep configImportBlockReason()?.let before " +
                "configBackupImportFlow().inspect; gate=$inspectGateAt flow=$inspectFlowAt " +
                "body=$inspectBody",
            inspectGateAt >= 0 && inspectFlowAt > inspectGateAt
        )

        val applyBody = functionBlock(source, "fun applyConfigBackup(")
        val applyStart = applyBody.trim().removePrefix("{").trimStart()
        assertTrue(
            "applyConfigBackup must check configImportBlockReason()?.let as its first statement " +
                "so an import is refused before any side effect; body=$applyBody",
            applyStart.startsWith("configImportBlockReason()?.let")
        )
        val applyGateAt = applyBody.indexOf("configImportBlockReason()?.let")
        val applyFlowAt = applyBody.indexOf("configBackupImportFlow().apply(")
        assertTrue(
            "applyConfigBackup must keep configImportBlockReason()?.let before " +
                "configBackupImportFlow().apply; gate=$applyGateAt flow=$applyFlowAt " +
                "body=$applyBody",
            applyGateAt >= 0 && applyFlowAt > applyGateAt
        )
    }

    @Test
    fun clearAllNoteGateIsPinnedAcrossTheViewModelAndTheApp() {
        val viewModel = stripComments(
            sourceAt("java/io/github/lionelsy/zoteroreader/ui/MainViewModel.kt")
        )

        val reasonBlock = callBlock(viewModel, "fun configImportBlockReason()")
        assertTrue(
            "configImportBlockReason must pass the unresolved clear-all note to the gate; " +
                "block=$reasonBlock",
            reasonBlock.contains("clearAllNoteUnresolved = clearAllNoteUnresolved.value")
        )
        assertTrue(
            "configImportBlockReason must keep passing the real write-time predicate; " +
                "block=$reasonBlock",
            reasonBlock.contains("credentialsPersistable = { prefs.canPersistCredentials }")
        )
        assertTrue(
            "the ViewModel must mirror the handoff's pendingNoteUnresolved flow as " +
                "clearAllNoteUnresolved; viewModel=$viewModel",
            viewModel.contains(
                "private val clearAllNoteUnresolved: StateFlow<Boolean> = " +
                    "clearAllHandoff.pendingNoteUnresolved"
            )
        )

        val syncStart = functionBlock(viewModel, "fun syncLibrary(")
            .trim().removePrefix("{").trimStart()
        assertTrue(
            "syncLibrary must refuse on an unresolved clear-all note as its first statement " +
                "so a manual sync cannot rewrite the library; body=$syncStart",
            syncStart.startsWith("if (rejectWhileBusyForSync()) return")
        )
        val rejectSyncBody = functionBlock(viewModel, "private fun rejectWhileBusyForSync(): Boolean")
        assertTrue(
            "rejectWhileBusyForSync must ask writeBlockReason to block on the unresolved " +
                "clear-all note; body=$rejectSyncBody",
            rejectSyncBody.contains("writeBlockReason(blockOnUnresolvedClearNote = true)")
        )

        val observer = functionBlock(viewModel, "private fun observeClearAllWipe()")
        assertTrue(
            "observeClearAllWipe must inspect clearAllHandoff.startupResumeRefused when no " +
                "outcome arrived; body=$observer",
            observer.contains("clearAllHandoff.startupResumeRefused")
        )
        assertTrue(
            "observeClearAllWipe must read clearAllHandoff.pendingNoteUnresolved.value; " +
                "body=$observer",
            observer.contains("clearAllHandoff.pendingNoteUnresolved.value")
        )
        assertTrue(
            "observeClearAllWipe must enqueue the unsettled-note warning when start-up resume " +
                "was refused; body=$observer",
            observer.contains("clearAllUnsettledNoteNotice(deps.strings)")
        )
        assertTrue(
            "observeClearAllWipe must withdraw the note-remains warning by topic; body=$observer",
            observer.contains("snackbarQueue.removeTopic(CLEAR_ALL_NOTE_REMAINS_TOPIC)")
        )

        val app = stripComments(
            sourceAt("java/io/github/lionelsy/zoteroreader/ZoteroOdApp.kt")
        )
        assertTrue(
            "auto-sync must consult the controller's blocksNewWork (running or unresolved note)",
            app.contains("clearAllRunning = { clearAllData.blocksNewWork }")
        )
        assertFalse(
            "auto-sync must no longer look only at isRunning, which lets it write under an " +
                "unresolved note",
            app.contains("clearAllRunning = { clearAllData.isRunning.value }")
        )
        assertTrue(
            "the app must route marker-clear failures to a fixed non-fatal diagnostics tag",
            app.contains(
                "onNoteClearFailure = { SafeCrashRecorder.recordNonFatal(\"clear_all_note_clear\", it) }"
            )
        )
    }

    /**
     * Removes comments in two string-aware passes: block comments first (so a `//` inside a KDoc
     * cannot truncate the block), then line comments. Newlines inside removed comments are kept so
     * failure messages can still report the original line numbers.
     */
    private fun stripComments(source: String): String =
        stripLineComments(stripBlockComments(source))

    private fun stripBlockComments(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        while (i < source.length) {
            when {
                source.startsWith("//", i) -> {
                    // A line comment is left for the line pass so its body cannot be mistaken for
                    // a string or for a block comment opener here.
                    val newline = source.indexOf('\n', i)
                    val end = if (newline < 0) source.length else newline
                    out.append(source.substring(i, end))
                    i = end
                }
                source.startsWith("/*", i) -> {
                    var depth = 1
                    var j = i + 2
                    while (j < source.length && depth > 0) {
                        when {
                            source.startsWith("/*", j) -> {
                                depth++
                                j += 2
                            }
                            source.startsWith("*/", j) -> {
                                depth--
                                j += 2
                            }
                            else -> {
                                if (source[j] == '\n') out.append('\n')
                                j++
                            }
                        }
                    }
                    i = j
                }
                source[i] == '"' || source[i] == '\'' -> {
                    val end = literalEnd(source, i)
                    out.append(source.substring(i, end))
                    i = end
                }
                else -> {
                    out.append(source[i])
                    i++
                }
            }
        }
        return out.toString()
    }

    private fun stripLineComments(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        while (i < source.length) {
            when {
                source.startsWith("//", i) -> {
                    val newline = source.indexOf('\n', i)
                    i = if (newline < 0) source.length else newline
                }
                source[i] == '"' || source[i] == '\'' -> {
                    val end = literalEnd(source, i)
                    out.append(source.substring(i, end))
                    i = end
                }
                else -> {
                    out.append(source[i])
                    i++
                }
            }
        }
        return out.toString()
    }

    /**
     * Returns the index just past the string or char literal starting at [start], so comment
     * markers inside literals are copied instead of treated as comments. Raw strings end at the
     * next triple quote; quoted strings and chars honour backslash escapes.
     */
    private fun literalEnd(source: String, start: Int): Int {
        if (source.startsWith("\"\"\"", start)) {
            val close = source.indexOf("\"\"\"", start + 3)
            return if (close < 0) source.length else close + 3
        }
        val quote = source[start]
        var i = start + 1
        while (i < source.length) {
            when (source[i]) {
                '\\' -> i += 2
                quote -> return i + 1
                else -> i++
            }
        }
        return source.length
    }
}
