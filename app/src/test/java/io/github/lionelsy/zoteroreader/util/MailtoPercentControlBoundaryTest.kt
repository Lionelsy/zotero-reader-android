package io.github.lionelsy.zoteroreader.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * P2-4 behaviour tests (red on the baseline): a malformed `%` escape must never hide a following
 * percent-encoded control byte, and percent escapes must be parsed with strict ASCII hex digits
 * (no signs, no Unicode decimal digits, no short escapes).
 *
 * All symbols here exist on the baseline, so the file compiles and fails at run time.
 */
class MailtoPercentControlBoundaryTest {

    @Test
    fun normalizeSafeMailtoUrl_rejectsControlEscapesBehindMalformedPercentPrefixes() {
        val rejected = listOf(
            // A malformed escape directly before a control escape (the original blind spot).
            "mailto:author@example.org?subject=x%D%0A",
            "mailto:author@example.org?subject=x%D%0a",
            "mailto:author@example.org?subject=x%d%0A",
            "mailto:author@example.org?subject=x%2%0A",
            "mailto:author@example.org?subject=x%%0A",
            "mailto:author@example.org?subject=x%0%0A",
            "mailto:author@example.org?subject=x%G%0D",
            "mailto:author@example.org?subject=x%g%0d",
            "mailto:author@example.org?subject=x%D%7F",
            "mailto:author@example.org?subject=x%D%7f",
            "mailto:author@example.org?subject=x%2%00",
            "mailto:author@example.org?subject=x%D%00",
            "mailto:author@example.org?subject=x%D%09",
            "mailto:author@example.org?subject=x%D%0D",
            "mailto:author@example.org?subject=x%D%1F",
            // A malformed escape at the start of the query value.
            "mailto:author@example.org?subject=%D%0A",
            "mailto:author@example.org?subject=%D%0a",
            "mailto:author@example.org?subject=%%0D",
            "mailto:author@example.org?subject=%0%0A",
            "mailto:author@example.org?subject=%G%0d",
            // Chains of malformed and control escapes in every position.
            "mailto:author@example.org?subject=%D%D%0A",
            "mailto:author@example.org?subject=%0%0%0A",
            "mailto:author@example.org?subject=%%%0A",
            "mailto:author@example.org?subject=%D%0A%0D",
            "mailto:author@example.org?body=%-%0A",
            "mailto:author@example.org?body=x%D%7f",
            "mailto:author@example.org?body=x%%7F",
            "mailto:author@example.org?subject=100%D%0A",
            "mailto:author@example.org?subject=%25%0A",
            // Further control bytes behind a malformed prefix and the plain forms (stay rejected).
            "mailto:author@example.org?subject=x%D%0B",
            "mailto:author@example.org?subject=x%D%0C",
            "mailto:author@example.org?subject=%00",
            "mailto:author@example.org?subject=%0a",
            "mailto:author@example.org?subject=%0D%0A",
            "mailto:author@example.org?subject=%09",
            "mailto:author@example.org?subject=%7F"
        )
        for (input in rejected) {
            assertNull("Expected rejection for: $input", ExternalPdfOpener.normalizeSafeMailtoUrl(input))
        }
    }

    @Test
    fun normalizeSafeMailtoUrl_acceptsLiteralAndStrictlyNonControlPercentSequences() {
        val accepted = listOf(
            "mailto:author@example.org?subject=Paper%20request",
            "mailto:author@example.org?subject=50%25",
            "mailto:author@example.org?subject=100%25",
            "mailto:author@example.org?subject=100%250A",
            "mailto:author@example.org?subject=100%",
            "mailto:author@example.org?subject=%",
            "mailto:author@example.org?subject=%A",
            "mailto:author@example.org?subject=%2B%3F",
            "mailto:author@example.org?subject=%7e",
            "mailto:author@example.org?subject=%80",
            "mailto:author@example.org?subject=a%20b%2Dc",
            // Malformed but non-control escapes are literals: strict ASCII hex digits must not
            // turn a sign into a numeric control byte.
            "mailto:author@example.org?subject=x%+A",
            "mailto:author@example.org?subject=x%-1",
            "mailto:author@example.org?subject=x%-A"
        )
        for (input in accepted) {
            assertEquals(
                "Expected acceptance for: $input",
                input,
                ExternalPdfOpener.normalizeSafeMailtoUrl(input)
            )
        }
    }

    @Test
    fun normalizeSafeMailtoUrl_recipientDecodingRejectsSignedAndNonAsciiHexDigits() {
        val rejected = listOf(
            "mailto:a%-1@example.org",
            "mailto:a%-A@example.org",
            "mailto:a%+A@example.org",
            "mailto:a%2G@example.org",
            "mailto:a%@example.org",
            "mailto:a%2@example.org",
            "mailto:a%0d%0aBcc@example.org",
            "mailto:a%20@example.org",
            // Unicode decimal digits are not ASCII hex digits.
            "mailto:a%\uFF13\uFF11@example.org",
            "mailto:a%\uFF12\uFF13@example.org"
        )
        for (input in rejected) {
            assertNull("Expected rejection for: $input", ExternalPdfOpener.normalizeSafeMailtoUrl(input))
        }

        val acceptedRecipients = listOf(
            "mailto:user%40example.org",
            "mailto:user%2Btag@example.org",
            // Percent decoding stays a byte-to-Char mapping, not a UTF-8 decode: the bytes
            // E2 80 A8 become three latin-1 characters, none of which is a control or whitespace.
            "mailto:a%E2%80%A8@example.org",
            "mailto:\u8BBA\u6587@example.org"
        )
        for (input in acceptedRecipients) {
            assertEquals(
                "Expected acceptance for: $input",
                input,
                ExternalPdfOpener.normalizeSafeMailtoUrl(input)
            )
        }
    }

    @Test
    fun emailIntentPlan_rejectsMalformedPercentPrefixBeforeControlEscape() {
        assertNull(
            "a malformed % must not hide a following %0A in the mail intent",
            ExternalPdfOpener.emailIntentPlan("mailto:author@example.org?subject=x%D%0A")
        )
        assertNull(
            "a malformed % must not hide a following %0D in the mail intent",
            ExternalPdfOpener.emailIntentPlan("mailto:author@example.org?subject=x%%0D")
        )

        val plan = ExternalPdfOpener.emailIntentPlan("mailto:author@example.org?subject=Paper%20request")
        assertNotNull(plan)
        assertEquals("android.intent.action.SENDTO", plan?.action)
        assertEquals("mailto:author@example.org?subject=Paper%20request", plan?.uri)
    }
}
