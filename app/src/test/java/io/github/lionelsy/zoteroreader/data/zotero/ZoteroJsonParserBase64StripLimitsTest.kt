package io.github.lionelsy.zoteroreader.data.zotero

import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test

private class StripCountingCharSequence(private val value: String) : CharSequence {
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
        throw UnsupportedOperationException("toString must not be called on StripCountingCharSequence")
}

/**
 * Wave 2a red-newapi tests for the bounded base64 strip core: linear read bounds, small-input
 * fast paths, frozen checkpoint values, cancellation at the k-th callback, wrapper/null
 * convention and Error propagation (P2-12, DESIGN-A §6.2.4 N2).
 *
 * Red on baseline by compile-unresolved: `stripInlineBase64DataUrisCore(CharSequence, () -> Unit)`
 * does not exist at `1fc18929`. Uses only `length`/`get(index)` via [StripCountingCharSequence];
 * `subSequence`/`toString` throw to catch copy-based implementations.
 */
class ZoteroJsonParserBase64StripLimitsTest {

    @Test
    fun n2StripCountingBoundDataRepeat() {
        val smallInput = "data:".repeat(20_000)
        assertEquals(100_000, smallInput.length)
        val smallCs = StripCountingCharSequence(smallInput)
        assertNull(ZoteroJsonParser.stripInlineBase64DataUrisCore(smallCs, {}))
        val smallGets = smallCs.gets
        assertTrue("smallGets=$smallGets", smallGets <= 24L * smallInput.length)
        assertTrue("smallGets=$smallGets", smallGets >= smallInput.length - 16L)

        val largeInput = "data:".repeat(40_000)
        assertEquals(200_000, largeInput.length)
        val largeCs = StripCountingCharSequence(largeInput)
        assertNull(ZoteroJsonParser.stripInlineBase64DataUrisCore(largeCs, {}))
        val largeGets = largeCs.gets
        assertTrue("largeGets=$largeGets", largeGets <= 24L * largeInput.length)
        assertTrue("largeGets=$largeGets", largeGets >= largeInput.length - 16L)
        assertTrue(
            "smallGets=$smallGets largeGets=$largeGets",
            largeGets.toDouble() <= 2.5 * smallGets.toDouble() + 64.0
        )
    }

    @Test
    fun n2StripCountingBoundOtherMalformed() {
        // (1) Long non-marker "data:" tail.
        val longTail = "data:" + "x".repeat(199_990)
        assertEquals(199_995, longTail.length)
        val longTailCs = StripCountingCharSequence(longTail)
        assertNull(ZoteroJsonParser.stripInlineBase64DataUrisCore(longTailCs, {}))
        assertTrue(longTailCs.gets <= 24L * longTail.length)

        // (2) Repeated "data: " blocks.
        val spaced = "data: ".repeat(33_000)
        assertEquals(198_000, spaced.length)
        val spacedCs = StripCountingCharSequence(spaced)
        assertNull(ZoteroJsonParser.stripInlineBase64DataUrisCore(spacedCs, {}))
        assertTrue(spacedCs.gets <= 24L * spaced.length)

        // (3) Repeated accepted blocks: every other block is stripped, swallowing the next "data".
        val block = "data:image/png;" + "x".repeat(70) + ";base64," + "A".repeat(80)
        assertEquals(173, block.length)
        val repeatedAccepted = block.repeat(200)
        assertEquals(34_600, repeatedAccepted.length)
        val acceptedCs = StripCountingCharSequence(repeatedAccepted)
        val acceptedOut = ZoteroJsonParser.stripInlineBase64DataUrisCore(acceptedCs, {})
        val expectedAccepted =
            (":image/png;" + "x".repeat(70) + ";base64," + "A".repeat(80)).repeat(100)
        assertEquals(16_900, expectedAccepted.length)
        assertEquals(expectedAccepted, acceptedOut)
        assertTrue(acceptedCs.gets <= 24L * repeatedAccepted.length)

        // (4) Repeated short-payload blocks never strip.
        val shortPayloads = ("data:;base64," + "A".repeat(10)).repeat(1_000)
        assertEquals(23_000, shortPayloads.length)
        val shortCs = StripCountingCharSequence(shortPayloads)
        assertNull(ZoteroJsonParser.stripInlineBase64DataUrisCore(shortCs, {}))
        assertTrue(shortCs.gets <= 24L * shortPayloads.length)

        // (5) Dense ';' family (worst measured constant ~21.49n) and 2n scaling.
        val semiSmallInput = "data:;".repeat(12_500)
        assertEquals(75_000, semiSmallInput.length)
        val semiSmallCs = StripCountingCharSequence(semiSmallInput)
        assertNull(ZoteroJsonParser.stripInlineBase64DataUrisCore(semiSmallCs, {}))
        assertTrue(semiSmallCs.gets <= 24L * semiSmallInput.length)

        val semiLargeInput = "data:;".repeat(25_000)
        assertEquals(150_000, semiLargeInput.length)
        val semiLargeCs = StripCountingCharSequence(semiLargeInput)
        assertNull(ZoteroJsonParser.stripInlineBase64DataUrisCore(semiLargeCs, {}))
        assertTrue(semiLargeCs.gets <= 24L * semiLargeInput.length)
        assertTrue(
            "semiSmall=${semiSmallCs.gets} semiLarge=${semiLargeCs.gets}",
            semiLargeCs.gets.toDouble() <= 2.5 * semiSmallCs.gets.toDouble() + 64.0
        )

        val dataSmallInput = "data:".repeat(10_000)
        val dataSmallCs = StripCountingCharSequence(dataSmallInput)
        assertNull(ZoteroJsonParser.stripInlineBase64DataUrisCore(dataSmallCs, {}))
        assertTrue(dataSmallCs.gets <= 24L * dataSmallInput.length)

        val dataLargeInput = "data:".repeat(20_000)
        val dataLargeCs = StripCountingCharSequence(dataLargeInput)
        assertNull(ZoteroJsonParser.stripInlineBase64DataUrisCore(dataLargeCs, {}))
        assertTrue(dataLargeCs.gets <= 24L * dataLargeInput.length)
        assertTrue(
            "dataSmall=${dataSmallCs.gets} dataLarge=${dataLargeCs.gets}",
            dataLargeCs.gets.toDouble() <= 2.5 * dataSmallCs.gets.toDouble() + 64.0
        )
    }

    @Test
    fun n2StripSmallInputFastPath() {
        val input76 = "data:;base64," + "A".repeat(63)
        assertEquals(76, input76.length)
        val cs76 = StripCountingCharSequence(input76)
        var calls76 = 0
        assertNull(ZoteroJsonParser.stripInlineBase64DataUrisCore(cs76) { calls76++ })
        assertEquals(0L, cs76.gets)
        assertEquals(1, calls76)

        val input77 = "data:;base64," + "A".repeat(64)
        assertEquals(77, input77.length)
        val cs77 = StripCountingCharSequence(input77)
        var calls77 = 0
        val out77 = ZoteroJsonParser.stripInlineBase64DataUrisCore(cs77) { calls77++ }
        assertEquals("", out77)
        assertEquals(78L, cs77.gets)
        assertTrue(cs77.gets <= 8L * input77.length)
        assertTrue(cs77.gets < 8192L)
        assertEquals(1, calls77)

        val noData = "x".repeat(1_000)
        val noDataCs = StripCountingCharSequence(noData)
        var noDataCalls = 0
        assertNull(ZoteroJsonParser.stripInlineBase64DataUrisCore(noDataCs) { noDataCalls++ })
        assertEquals(996L, noDataCs.gets)
        assertEquals(1, noDataCalls)
    }

    @Test
    fun n2StripCheckpointExactFormula() {
        val smallInput = "data:".repeat(20_000)
        val smallCs = StripCountingCharSequence(smallInput)
        var smallCalls = 0
        assertNull(ZoteroJsonParser.stripInlineBase64DataUrisCore(smallCs) { smallCalls++ })
        assertEquals(1_919_126L, smallCs.gets)
        assertEquals(235, smallCalls)
        assertEquals(1L + smallCs.gets / 8192L, smallCalls.toLong())
        assertTrue(smallCalls >= 1 + (smallInput.length - 16) / 8192)

        val largeInput = "data:".repeat(40_000)
        val largeCs = StripCountingCharSequence(largeInput)
        var largeCalls = 0
        assertNull(ZoteroJsonParser.stripInlineBase64DataUrisCore(largeCs) { largeCalls++ })
        assertEquals(3_839_126L, largeCs.gets)
        assertEquals(469, largeCalls)
        assertEquals(1L + largeCs.gets / 8192L, largeCalls.toLong())
        assertTrue(largeCalls >= 1 + (largeInput.length - 16) / 8192)

        val tinyCs = StripCountingCharSequence("data:;base64," + "A".repeat(63))
        var tinyCalls = 0
        assertNull(ZoteroJsonParser.stripInlineBase64DataUrisCore(tinyCs) { tinyCalls++ })
        assertEquals(0L, tinyCs.gets)
        assertEquals(1, tinyCalls)

        val noDataInput = "x".repeat(100_000)
        val noDataCs = StripCountingCharSequence(noDataInput)
        var noDataCalls = 0
        assertNull(ZoteroJsonParser.stripInlineBase64DataUrisCore(noDataCs) { noDataCalls++ })
        assertEquals(99_996L, noDataCs.gets)
        assertEquals(13, noDataCalls)
        assertEquals(1L + noDataCs.gets / 8192L, noDataCalls.toLong())

        val longTailInput = "data:" + "x".repeat(199_990)
        val longTailCs = StripCountingCharSequence(longTailInput)
        var longTailCalls = 0
        assertNull(ZoteroJsonParser.stripInlineBase64DataUrisCore(longTailCs) { longTailCalls++ })
        assertEquals(200_082L, longTailCs.gets)
        assertEquals(25, longTailCalls)
        assertEquals(1L + longTailCs.gets / 8192L, longTailCalls.toLong())
        assertTrue(longTailCalls >= 1 + (longTailInput.length - 16) / 8192)
    }

    @Test
    fun n2StripCancellationAtKthCallback() {
        val input = "data:".repeat(20_000)
        for (k in listOf(1, 2, 10, 100, 233)) {
            val ce = CancellationException("stop")
            var calls = 0
            val cs = StripCountingCharSequence(input)
            val check: () -> Unit = {
                calls++
                if (calls == k) throw ce
            }
            val thrown = assertThrows(CancellationException::class.java) {
                ZoteroJsonParser.stripInlineBase64DataUrisCore(cs, check)
            }
            assertSame(ce, thrown)
            assertEquals(k, calls)
            if (k == 1) {
                assertEquals(0L, cs.gets)
            } else {
                assertEquals((k - 1).toLong() * 8192L, cs.gets)
                assertTrue(cs.gets < 1_919_126L)
            }
        }

        val ceEarly = CancellationException("early")
        val shortCs = StripCountingCharSequence("data:;base64," + "A".repeat(63))
        var earlyCalls = 0
        val earlyCheck: () -> Unit = {
            earlyCalls++
            if (earlyCalls == 1) throw ceEarly
        }
        val earlyThrown = assertThrows(CancellationException::class.java) {
            ZoteroJsonParser.stripInlineBase64DataUrisCore(shortCs, earlyCheck)
        }
        assertSame(ceEarly, earlyThrown)
        assertEquals(0L, shortCs.gets)

        val n77Cs = StripCountingCharSequence("data:;base64," + "A".repeat(64))
        var n77Calls = 0
        val n77Out = ZoteroJsonParser.stripInlineBase64DataUrisCore(n77Cs) { n77Calls++ }
        assertEquals("", n77Out)
        assertEquals(1, n77Calls)
        assertEquals(78L, n77Cs.gets)

        val ceLate = CancellationException("never-reached")
        var lateCalls = 0
        val lateCs = StripCountingCharSequence(input)
        val lateOut = ZoteroJsonParser.stripInlineBase64DataUrisCore(lateCs) {
            lateCalls++
            if (lateCalls == 236) throw ceLate
        }
        assertNull(lateOut)
        assertEquals(235, lateCalls)
        assertEquals(1_919_126L, lateCs.gets)
    }

    @Test
    fun n2StripCoreEqualsWrapperAndNullConvention() {
        val cases = listOf(
            "plain" to false,
            ("data:;base64," + "A".repeat(64)) to true,
            ("data:;base64," + "A".repeat(63)) to false,
            ("data:" + "x".repeat(90) + ";base64," + "A".repeat(100)) to true,
            ("data:" + "x".repeat(91) + ";base64," + "A".repeat(100)) to false,
            ("data:data:" + "x".repeat(86) + ";base64," + "D".repeat(120) + "end") to true,
            ("<img src=\"data:image/png;base64," + "A".repeat(100) + "\">") to true
        )
        for ((input, strips) in cases) {
            val core = ZoteroJsonParser.stripInlineBase64DataUrisCore(input)
            val wrapper = ZoteroJsonParser.stripInlineBase64DataUris(input)
            assertEquals(wrapper, core ?: input)
            if (strips) {
                assertNotNull(input, core)
                assertEquals(wrapper, core)
            } else {
                assertNull(input, core)
            }
        }

        val countingStripped = StripCountingCharSequence("data:;base64," + "A".repeat(64))
        assertEquals("", ZoteroJsonParser.stripInlineBase64DataUrisCore(countingStripped))
        val countingKept = StripCountingCharSequence("data:" + "x".repeat(91) + ";base64," + "A".repeat(100))
        assertNull(ZoteroJsonParser.stripInlineBase64DataUrisCore(countingKept))
    }

    @Test
    fun n2StripCoreErrorPropagates() {
        val boom = AssertionError("boom")
        val cs = StripCountingCharSequence("data:".repeat(20_000))
        val check: () -> Unit = { throw boom }
        val thrown = assertThrows(AssertionError::class.java) {
            ZoteroJsonParser.stripInlineBase64DataUrisCore(cs, check)
        }
        assertSame(boom, thrown)
        assertEquals(0L, cs.gets)
    }
}
