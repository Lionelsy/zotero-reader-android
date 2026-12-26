package io.github.lionelsy.zoteroreader.data.zotero

import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test

private class CountingCharSequence(private val value: String) : CharSequence {
    var gets: Long = 0L
        private set
    var maxIndex: Int = -1
        private set

    override val length: Int get() = value.length

    override fun get(index: Int): Char {
        if (index < 0 || index >= value.length) {
            gets++
            throw IndexOutOfBoundsException("index=$index length=${value.length}")
        }
        gets++
        if (index > maxIndex) maxIndex = index
        return value[index]
    }

    override fun subSequence(startIndex: Int, endIndex: Int): CharSequence =
        throw UnsupportedOperationException("subSequence must not be called")

    override fun toString(): String =
        throw UnsupportedOperationException("toString must not be called on CountingCharSequence")
}

private data class PlainTextCounterexample(
    val input: String,
    val expected: String,
    val expectedGets: Long,
    val expectedCalls: Int
)

/**
 * Wave 2a red-newapi tests for plain-text linearity, scan bounds, access-step checkpoints and
 * cooperative cancellation (P2-28 + P2-12, DESIGN-A §6.2.2 N1).
 *
 * Red on baseline by compile-unresolved: the `plainTextOfNoteHtml(CharSequence, checkCancelled)`
 * overload does not exist at `1fc18929`. Uses only `length`/`get(index)` through
 * [CountingCharSequence]; `subSequence`/`toString` throw to catch copy-based implementations.
 */
class ZoteroJsonParserLinearLimitsTest {

    private fun plainTextGets(input: String): Long {
        val cs = CountingCharSequence(input)
        ZoteroJsonParser.plainTextOfNoteHtml(cs)
        return cs.gets
    }

    @Test
    fun n1PlainTextCountingBound() {
        for (k in listOf(4_000, 8_000)) {
            val cases = listOf(
                "<script>".repeat(k) to "",
                "<style>".repeat(k) to "",
                "<!--".repeat(k) to "",
                "<p".repeat(k) to "<p".repeat(k),
                "<".repeat(k) to "<".repeat(k),
                "<a title=\"".repeat(k) to "<a title=\"".repeat(k),
                "<a title=\"" + "x".repeat(6 * k) to ("<a title=\"" + "x".repeat(6 * k)),
                "<b>".repeat(k) to "",
                "<script>" + "<".repeat(6 * k) + "</script>ok" to "ok",
                "<p>ok</p>" + "< ".repeat(k) to ("ok\n" + "< ".repeat(k).trimEnd())
            )
            for ((input, expected) in cases) {
                val n = minOf(input.length, 500_000)
                val cs = CountingCharSequence(input)
                var calls = 0
                val out = ZoteroJsonParser.plainTextOfNoteHtml(cs) { calls++ }
                val label = "k=$k len=${input.length} prefix=${input.take(16)}"
                assertEquals(label, expected, out)
                assertTrue("$label gets=${cs.gets} n=$n", cs.gets <= 16L * n + 64L)
                assertTrue("$label gets=${cs.gets} n=$n", cs.gets >= n.toLong())
                assertTrue("$label maxIndex=${cs.maxIndex}", cs.maxIndex < 500_000)
                assertTrue("$label maxIndex=${cs.maxIndex} n=$n", cs.maxIndex < n)
                assertEquals(label, 1L + cs.gets / 8192L, calls.toLong())
            }
        }

        val representatives = listOf(
            PlainTextCounterexample("a".repeat(100_000), "a".repeat(100_000), 100_000L, 13),
            PlainTextCounterexample("<".repeat(100_000), "<".repeat(100_000), 199_999L, 25),
            PlainTextCounterexample("<script>".repeat(100_000), "", 562_507L, 69)
        )
        for (case in representatives) {
            val cs = CountingCharSequence(case.input)
            var calls = 0
            val out = ZoteroJsonParser.plainTextOfNoteHtml(cs) { calls++ }
            assertEquals(case.expected, out)
            assertEquals(case.expectedGets, cs.gets)
            assertEquals(case.expectedCalls, calls)
            assertEquals(1L + cs.gets / 8192L, calls.toLong())
            assertTrue(cs.maxIndex < 500_000)
        }
    }

    @Test
    fun n1PlainTextScalingRatio() {
        val pairs = listOf(
            "<script>".repeat(2_000) to "<script>".repeat(4_000),
            "<style>".repeat(2_000) to "<style>".repeat(4_000),
            "<!--".repeat(2_000) to "<!--".repeat(4_000),
            "<p".repeat(2_000) to "<p".repeat(4_000),
            "<".repeat(2_000) to "<".repeat(4_000),
            "<a title=\"".repeat(2_000) to "<a title=\"".repeat(4_000),
            "<a title=\"" + "x".repeat(12_000) to ("<a title=\"" + "x".repeat(24_000)),
            "<b>".repeat(2_000) to "<b>".repeat(4_000),
            "<script>" + "<".repeat(12_000) + "</script>ok" to ("<script>" + "<".repeat(24_000) + "</script>ok"),
            "<p>ok</p>" + "< ".repeat(2_000) to ("<p>ok</p>" + "< ".repeat(4_000))
        )
        for ((index, pair) in pairs.withIndex()) {
            val small = plainTextGets(pair.first)
            val large = plainTextGets(pair.second)
            assertTrue(
                "pair #$index small=$small large=$large",
                large.toDouble() <= 2.5 * small.toDouble() + 64.0
            )
        }
    }

    @Test
    fun n1PlainTextScanLimitCapsReads() {
        val input = "<script>".repeat(100_000)
        val cs = CountingCharSequence(input)
        var calls = 0
        val out = ZoteroJsonParser.plainTextOfNoteHtml(cs) { calls++ }
        assertEquals("", out)
        assertTrue(cs.gets <= 16L * 500_000 + 64L)
        assertTrue(cs.maxIndex < 500_000)
        assertEquals(1L + cs.gets / 8192L, calls.toLong())
        assertEquals(562_507L, cs.gets)
        assertEquals(69, calls)
        assertEquals(499_999, cs.maxIndex)
    }

    @Test
    fun n1PlainTextCheckpointLowerBound() {
        val cases = listOf(
            PlainTextCounterexample("<script>".repeat(10_000), "", 90_007L, 11),
            PlainTextCounterexample("a".repeat(100_000), "a".repeat(100_000), 100_000L, 13),
            PlainTextCounterexample("<".repeat(100_000), "<".repeat(100_000), 199_999L, 25)
        )
        for (case in cases) {
            val end = minOf(case.input.length, 500_000)
            val cs = CountingCharSequence(case.input)
            val getsAt = mutableListOf<Long>()
            var calls = 0
            val out = ZoteroJsonParser.plainTextOfNoteHtml(cs) {
                calls++
                getsAt += cs.gets
            }
            assertEquals(case.expected, out)
            assertEquals(case.expectedGets, cs.gets)
            assertEquals(case.expectedCalls, calls)
            assertEquals(1L + cs.gets / 8192L, calls.toLong())
            assertTrue("calls=$calls end=$end", calls >= 1 + end / 8192)
            assertEquals(calls, getsAt.size)
            assertEquals(0L, getsAt[0])
            for (k in 2..calls) {
                assertEquals("callback #$k of len=${case.input.length}", (k - 1).toLong() * 8192L, getsAt[k - 1])
            }
            for (k in 1 until calls) {
                assertEquals("adjacent delta at callback #${k + 1}", 8192L, getsAt[k] - getsAt[k - 1])
            }
        }

        val empty = CountingCharSequence("")
        var emptyCalls = 0
        val emptyOut = ZoteroJsonParser.plainTextOfNoteHtml(empty) { emptyCalls++ }
        assertEquals("", emptyOut)
        assertEquals(0L, empty.gets)
        assertEquals(1, emptyCalls)
    }

    @Test
    fun n1PlainTextCheckpointCounterexamples() {
        val cases = listOf(
            PlainTextCounterexample(
                "a".repeat(8192) + "<!--",
                "a".repeat(8192),
                8_196L,
                2
            ),
            PlainTextCounterexample(
                "a".repeat(8192) + "<!-->" + "a".repeat(8188),
                "a".repeat(16380),
                16_385L,
                3
            ),
            PlainTextCounterexample(
                "<br" + " ".repeat(499_000) + ">",
                "",
                998_009L,
                122
            ),
            PlainTextCounterexample(
                "<script></script" + " ".repeat(499_000) + ">",
                "",
                499_026L,
                61
            ),
            PlainTextCounterexample(
                "<a title=\"" + "x".repeat(16380),
                "<a title=\"" + "x".repeat(16380),
                32_783L,
                5
            ),
            PlainTextCounterexample(
                "<br" + " ".repeat(499_995) + ">x",
                "x",
                1_000_000L,
                123
            ),
            PlainTextCounterexample(
                "<script>" + "</script" + " ".repeat(499_980),
                "",
                999_991L,
                123
            )
        )
        for (example in cases) {
            val end = minOf(example.input.length, 500_000)
            val cs = CountingCharSequence(example.input)
            val getsAt = mutableListOf<Long>()
            var calls = 0
            val out = ZoteroJsonParser.plainTextOfNoteHtml(cs) {
                calls++
                getsAt += cs.gets
            }
            val label = "len=${example.input.length}"
            assertEquals(label, example.expected, out)
            assertEquals(label, example.expectedGets, cs.gets)
            assertEquals(label, example.expectedCalls, calls)
            assertEquals(label, 1L + cs.gets / 8192L, calls.toLong())
            assertTrue("$label calls=$calls end=$end", calls >= 1 + end / 8192)
            assertTrue("$label maxIndex=${cs.maxIndex} end=$end", cs.maxIndex < end)
            assertEquals(label, calls, getsAt.size)
            assertEquals(label, 0L, getsAt[0])
            for (k in 2..calls) {
                assertEquals("$label callback #$k", (k - 1).toLong() * 8192L, getsAt[k - 1])
            }
            for (k in 1 until calls) {
                val delta = getsAt[k] - getsAt[k - 1]
                assertTrue("$label delta=$delta at callback #${k + 1}", delta <= 8192L)
                assertEquals("$label adjacent delta at callback #${k + 1}", 8192L, delta)
            }
        }
    }

    @Test
    fun n1PlainTextCancellationAtKthCallback() {
        val input = "<script>".repeat(10_000)
        for (k in listOf(1, 2, 5, 10)) {
            val ce = CancellationException("stop")
            var calls = 0
            val cs = CountingCharSequence(input)
            val check: () -> Unit = {
                calls++
                if (calls == k) throw ce
            }
            val thrown = assertThrows(CancellationException::class.java) {
                ZoteroJsonParser.plainTextOfNoteHtml(cs, check)
            }
            assertSame(ce, thrown)
            assertEquals(k, calls)
            if (k == 1) {
                assertEquals(0L, cs.gets)
            } else {
                assertEquals((k - 1).toLong() * 8192L, cs.gets)
            }
        }

        val ceNotReached = CancellationException("never-reached")
        var lateCalls = 0
        val lateCs = CountingCharSequence(input)
        val lateCheck: () -> Unit = {
            lateCalls++
            if (lateCalls == 12) throw ceNotReached
        }
        val out = ZoteroJsonParser.plainTextOfNoteHtml(lateCs, lateCheck)
        assertEquals("", out)
        assertEquals(11, lateCalls)
        assertEquals(90_007L, lateCs.gets)
    }

    @Test
    fun n1PlainTextNonCancellationExceptionNotSwallowed() {
        val boom = AssertionError("boom")
        val cs = CountingCharSequence("a".repeat(20_000))
        val check: () -> Unit = { throw boom }
        val thrown = assertThrows(AssertionError::class.java) {
            ZoteroJsonParser.plainTextOfNoteHtml(cs, check)
        }
        assertSame(boom, thrown)
        assertEquals(0L, cs.gets)
    }
}
