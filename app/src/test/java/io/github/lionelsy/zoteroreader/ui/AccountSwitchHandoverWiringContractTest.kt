package io.github.lionelsy.zoteroreader.ui

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Wiring guard for handing a confirmed Key switch from `MainViewModel.confirmZoteroAccountSwitch`
 * to `ZoteroKeyChangeController.confirmSwitch`.
 *
 * Whether the maintenance lease is held while the switch waits, whether the library generation is
 * advanced before its start epoch is captured, whether the PDF transfers are only stopped from the
 * second wait, and whether the lease and the maintenance token are closed on every exit can only
 * be verified on a real device: `MainViewModel` cannot be built on the plain JVM. This source scan
 * reads the text of `MainViewModel.kt` and pins that wiring. No instrumentation test covers it, so
 * after changing the wiring check on a device that a confirmed switch still waits for the writers
 * and the transfers and releases both afterwards.
 */
class AccountSwitchHandoverWiringContractTest {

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

    /** The comment-free source of `MainViewModel.confirmZoteroAccountSwitch`, braces included. */
    private fun confirmAccountSwitchBody(): String {
        val source = stripComments(
            sourceAt("java/io/github/lionelsy/zoteroreader/ui/MainViewModel.kt")
        )
        return functionBlock(source, "fun confirmZoteroAccountSwitch()")
    }

    private fun functionBlock(source: String, signature: String): String {
        val start = source.indexOf(signature)
        assertTrue("source must contain $signature", start >= 0)
        val open = source.indexOf('{', start + signature.length)
        assertTrue("missing body for $signature", open >= 0)
        return braceBlock(source, open)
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
    fun theLeaseIsTakenBeforeTheControllerIsAsked() {
        val body = confirmAccountSwitchBody()
        val leaseAt = body.indexOf("tryAcquireExclusive()")
        val controllerAt = body.indexOf("keyChange.confirmSwitch")
        val leaseNullAt = body.indexOf("lease == null")
        val refusedReturnAt = body.indexOf("return@launchClearableWriter")
        assertTrue(
            "confirmZoteroAccountSwitch must take the exclusive maintenance lease",
            leaseAt >= 0
        )
        assertTrue(
            "confirmZoteroAccountSwitch must hand the switch to keyChange.confirmSwitch(...)",
            controllerAt >= 0
        )
        assertTrue(
            "the maintenance lease must be taken before the controller is asked; " +
                "lease=$leaseAt controller=$controllerAt",
            leaseAt in 0 until controllerAt
        )
        assertTrue(
            "a refused maintenance lease must return from the writer; return=$refusedReturnAt",
            refusedReturnAt >= 0
        )
        assertTrue(
            "a refused maintenance lease must return before the controller is asked; " +
                "lease check=$leaseNullAt return=$refusedReturnAt controller=$controllerAt",
            leaseNullAt in 0 until refusedReturnAt && refusedReturnAt < controllerAt
        )
    }

    @Test
    fun theWaitMovesTheGenerationForwardFirstAndReturnsTheStartEpoch() {
        val body = confirmAccountSwitchBody()
        // In the baseline spelling the call's trailing lambda opens at `confirmSwitch {`; after
        // the fix it opens at `waitForWriters = {`. The first `{` after the call is that lambda
        // in both spellings.
        val lambda = functionBlock(body, "keyChange.confirmSwitch")
        val lambdaBody = lambda.substring(1, lambda.length - 1)
        val generationAt = lambdaBody.indexOf("zoteroAccountEpoch.incrementAndGet()")
        val startedAt = lambdaBody.indexOf("libraryEpoch()")
        val stopAllAt = lambdaBody.indexOf("clearableWriters.stopAll")
        val startedLine = Regex(
            """^\s*val\s+startedEpoch\s*(?::\s*Long)?\s*=\s*libraryEpoch\(\)\s*$""",
            RegexOption.MULTILINE
        )
        assertTrue(
            "the wait must advance the Zotero account generation; body=$lambdaBody",
            generationAt >= 0
        )
        assertTrue(
            "the wait must capture the library generation in a line of its own, " +
                "`val startedEpoch = libraryEpoch()`, so the epoch it returns is the captured " +
                "one and not a constant; body=$lambdaBody",
            startedLine.containsMatchIn(lambdaBody)
        )
        assertTrue(
            "the wait must stop the other writers after capturing its start epoch; " +
                "body=$lambdaBody",
            stopAllAt >= 0
        )
        assertTrue(
            "the wait must advance the generation, capture its start epoch and stop the other " +
                "writers in that order; generation=$generationAt started=$startedAt " +
                "stopAll=$stopAllAt; body=$lambdaBody",
            generationAt >= 0 && startedAt >= 0 && stopAllAt >= 0 &&
                generationAt < startedAt && startedAt < stopAllAt
        )
        assertEquals(
            "the wait must return the generation it captured as its last expression; " +
                "body=$lambdaBody",
            "startedEpoch",
            lambdaBody.lines().last { it.isNotBlank() }.trim()
        )
        assertFalse(
            "the wait must have no early return, so the generation is always returned; " +
                "body=$lambdaBody",
            Regex("""\breturn\b""").containsMatchIn(lambdaBody)
        )
        assertFalse(
            "the wait must not stop the PDF transfers or begin their maintenance: transfers " +
                "are stopped in the second wait, only after the controller has not stepped " +
                "aside; body=$lambdaBody",
            lambdaBody.contains("cancelAllAndAwait") || lambdaBody.contains("beginMaintenance")
        )
    }

    @Test
    fun theTransfersAreStoppedInASecondWaitReachedOnlyAfterTheFirst() {
        val body = confirmAccountSwitchBody()
        val first = functionBlock(body, "keyChange.confirmSwitch")
        val rest = body.substring(body.indexOf(first) + first.length)
        val stopTransfersCall = Regex("""^[\s,]*stopTransfers\s*=\s*""").find(rest)
        assertTrue(
            "confirmZoteroAccountSwitch must hand the controller a second wait, " +
                "stopTransfers = { ... }, right after the first wait's block; " +
                "body after the first wait=$rest",
            stopTransfersCall != null && stopTransfersCall.range.first == 0
        )
        val open = rest.indexOf('{', stopTransfersCall!!.range.last + 1)
        assertTrue(
            "the stopTransfers wait must open a braced lambda; body after the first wait=$rest",
            open >= 0
        )
        val transfers = braceBlock(rest, open)
        val transfersBody = transfers.substring(1, transfers.length - 1)
        // The assignment is what puts the token in the variable the finally block closes. A bare
        // beginMaintenance call would leave that variable empty, so the maintenance never ends.
        val tokenTaken =
            "token = coordinator.beginMaintenance(TransferMaintenanceReason.ACCOUNT_SWITCH)"
        val maintenanceAt = transfersBody.indexOf(tokenTaken)
        val cancelAt = transfersBody.indexOf("cancelAllAndAwait()")
        assertTrue(
            "the second wait must begin maintenance for the account switch and keep its token " +
                "in the variable the finally block closes; body=$transfersBody",
            maintenanceAt >= 0
        )
        assertTrue(
            "the second wait must cancel the PDF transfers and await them; body=$transfersBody",
            cancelAt >= 0
        )
        assertTrue(
            "the second wait must begin maintenance before cancelling the transfers; " +
                "maintenance=$maintenanceAt cancel=$cancelAt; body=$transfersBody",
            maintenanceAt < cancelAt
        )
        assertFalse(
            "the second wait must not advance or read the generation, stop the other writers, " +
                "clear another epoch or return early; body=$transfersBody",
            transfersBody.contains("zoteroAccountEpoch") ||
                transfersBody.contains("libraryEpoch()") ||
                transfersBody.contains("clearableWriters.stopAll") ||
                transfersBody.contains("clearAllEpoch") ||
                Regex("""\breturn\b""").containsMatchIn(transfersBody)
        )
    }

    @Test
    fun theLeaseAndTheMaintenanceTokenAreClosedInFinally() {
        val body = confirmAccountSwitchBody()
        val tryAt = body.indexOf("try {")
        assertTrue("the controller call must run inside a try block", tryAt >= 0)
        val tryBlock = braceBlock(body, tryAt + "try ".length)
        assertTrue(
            "the maintenance lease must cover the controller call inside try; " +
                "try block=$tryBlock",
            tryBlock.contains("keyChange.confirmSwitch")
        )
        val finallyAt = body.indexOf("finally {")
        assertTrue("the try block must have a finally block", finallyAt >= 0)
        assertTrue(
            "the finally block must follow the try block; try=$tryAt finally=$finallyAt",
            finallyAt >= tryAt + tryBlock.length
        )
        val finallyBlock = braceBlock(body, finallyAt + "finally ".length)
        assertTrue(
            "the maintenance token must be closed in finally; finally block=$finallyBlock",
            finallyBlock.contains("token?.close()")
        )
        assertTrue(
            "the maintenance lease must be closed in finally; finally block=$finallyBlock",
            finallyBlock.contains("lease?.close()")
        )
        val leaseCloses = Regex("""\blease!!\.close\(\)|\blease\?\.close\(\)""")
            .findAll(body)
            .toList()
        assertEquals(
            "the maintenance lease must be closed exactly once in the whole function, so a " +
                "second close (or an added `lease!!.close()`) is counted; body=$body",
            1,
            leaseCloses.size
        )
        assertTrue(
            "the one lease close must sit inside the finally block; close=" +
                "${leaseCloses.first().value} finally block=$finallyBlock",
            finallyBlock.contains(leaseCloses.first().value)
        )
        val tokenCloses = Regex("""\btoken!!\.close\(\)|\btoken\?\.close\(\)""")
            .findAll(body)
            .toList()
        assertEquals(
            "the maintenance token must be closed exactly once in the whole function, so a " +
                "second close (or an added `token!!.close()`) is counted; body=$body",
            1,
            tokenCloses.size
        )
        assertTrue(
            "the one token close must sit inside the finally block; close=" +
                "${tokenCloses.first().value} finally block=$finallyBlock",
            finallyBlock.contains(tokenCloses.first().value)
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
