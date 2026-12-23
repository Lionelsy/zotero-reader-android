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
 * advanced before its start epoch is captured, and whether the lease and the maintenance token are
 * closed on every exit can only be verified on a real device: `MainViewModel` cannot be built on
 * the plain JVM. This source scan reads the text of `MainViewModel.kt` and pins those three pieces
 * of wiring; the on-device counterpart is the instrumentation suite.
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
        val controllerAt = body.indexOf("keyChange.confirmSwitch {")
        val leaseNullAt = body.indexOf("lease == null")
        val refusedReturnAt = body.indexOf("return@launchClearableWriter")
        assertTrue(
            "confirmZoteroAccountSwitch must take the exclusive maintenance lease",
            leaseAt >= 0
        )
        assertTrue(
            "confirmZoteroAccountSwitch must hand the switch to keyChange.confirmSwitch { ... }",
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
        val lambda = functionBlock(body, "keyChange.confirmSwitch")
        val lambdaBody = lambda.substring(1, lambda.length - 1)
        val generationAt = lambda.indexOf("zoteroAccountEpoch.incrementAndGet()")
        val startedAt = lambda.indexOf("libraryEpoch()")
        val stopAllAt = lambda.indexOf("clearableWriters.stopAll")
        val transfersAt = lambda.indexOf("cancelAllAndAwait")
        assertTrue(
            "the wait must advance the Zotero account generation; body=$lambdaBody",
            generationAt >= 0
        )
        assertTrue(
            "the wait must capture the library generation after advancing it; body=$lambdaBody",
            startedAt >= 0
        )
        assertTrue(
            "the wait must stop other writers before waiting for transfers; body=$lambdaBody",
            stopAllAt >= 0
        )
        assertTrue(
            "the wait must wait for PDF transfers to stop; body=$lambdaBody",
            transfersAt >= 0
        )
        assertTrue(
            "the wait must advance the generation, capture its start epoch, stop the other " +
                "writers and wait for transfers in that order; generation=$generationAt " +
                "started=$startedAt stopAll=$stopAllAt transfers=$transfersAt",
            generationAt < startedAt && startedAt < stopAllAt && stopAllAt < transfersAt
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
    }

    @Test
    fun theLeaseAndTheMaintenanceTokenAreClosedInFinally() {
        val body = confirmAccountSwitchBody()
        val tryAt = body.indexOf("try {")
        assertTrue("the controller call must run inside a try block", tryAt >= 0)
        val tryBlock = braceBlock(body, tryAt + "try ".length)
        assertTrue(
            "the maintenance lease must cover the controller call inside try; try block=$tryBlock",
            tryBlock.contains("keyChange.confirmSwitch {")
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
