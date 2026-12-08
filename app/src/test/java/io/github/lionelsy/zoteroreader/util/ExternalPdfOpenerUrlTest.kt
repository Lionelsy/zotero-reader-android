package io.github.lionelsy.zoteroreader.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ExternalPdfOpenerUrlTest {

    @Test
    fun normalizeSafeExternalUrl_rejectsUnsafeSchemesCredentialsAndMalformedUrls() {
        val rejected = listOf(
            "",
            "   ",
            "file:///etc/passwd",
            "javascript:alert(1)",
            "intent://scan/#Intent;scheme=zxing;end",
            "content://io.github.lionelsy.zoteroreader.fileprovider/pdf_cache/a.pdf",
            "ftp://example.org/paper.pdf",
            "https://user:pw@example.org/paper",
            "https://user@example.org/paper",
            "https://",
            "http://",
            "https://ho\nst/paper",
            "https://example.org/a\r\nb",
            "//example.org/protocol-relative"
        )
        for (input in rejected) {
            assertNull("Expected rejection for: $input", ExternalPdfOpener.normalizeSafeExternalUrl(input))
        }
    }

    @Test
    fun normalizeSafeExternalUrl_acceptsValidHttpHttpsBareDoiAndBareDomain() {
        assertEquals(
            "https://doi.org/10.1234/abc",
            ExternalPdfOpener.normalizeSafeExternalUrl("10.1234/abc")
        )
        assertEquals(
            "https://doi.org/10.1234/abc",
            ExternalPdfOpener.normalizeSafeExternalUrl("doi:10.1234/abc")
        )
        assertEquals(
            "https://doi.org/10.1234/abc",
            ExternalPdfOpener.normalizeSafeExternalUrl("DOI: 10.1234/abc")
        )
        assertEquals(
            "https://www.example.org/paper",
            ExternalPdfOpener.normalizeSafeExternalUrl("www.example.org/paper")
        )
        assertEquals(
            "http://dx.doi.org/10.1000/x",
            ExternalPdfOpener.normalizeSafeExternalUrl("http://dx.doi.org/10.1000/x")
        )
        assertEquals(
            "https://ex.com/a?b=c#d",
            ExternalPdfOpener.normalizeSafeExternalUrl("https://ex.com/a?b=c#d")
        )
    }

    @Test
    fun normalizeSafeMailtoUrl_acceptsRealRecipientsAndHeaders() {
        assertEquals(
            "mailto:author@example.org",
            ExternalPdfOpener.normalizeSafeMailtoUrl("mailto:author@example.org")
        )
        assertEquals(
            "mailto:author@example.org",
            ExternalPdfOpener.normalizeSafeMailtoUrl("  MAILTO:author@example.org  ")
        )
        assertEquals(
            "mailto:a@example.org,b@example.org?subject=Paper%20request",
            ExternalPdfOpener.normalizeSafeMailtoUrl(
                "mailto:a@example.org,b@example.org?subject=Paper%20request"
            )
        )
    }

    @Test
    fun emailIntentPlan_isAlwaysSendToWithTheNormalizedMailtoUri() {
        val plan = ExternalPdfOpener.emailIntentPlan(
            "  MAILTO:author@example.org?subject=Paper%20request  "
        )

        assertEquals("android.intent.action.SENDTO", plan?.action)
        assertEquals("mailto:author@example.org?subject=Paper%20request", plan?.uri)
        assertNull("a web link is not a mail intent", ExternalPdfOpener.emailIntentPlan("https://example.org/paper"))
        assertNull(
            "a smuggled header line never reaches the plan",
            ExternalPdfOpener.emailIntentPlan("mailto:a%0d%0aBcc:evil@example.org")
        )
    }

    @Test
    fun normalizeSafeMailtoUrl_rejectsEncodedControlCharactersInTheQuery() {
        // A mail app percent-decodes the whole link before composing headers, so an encoded CR/LF,
        // tab, NUL or DEL after the recipient (?subject=..., ?body=...) is header injection too.
        val rejected = listOf(
            "mailto:author@example.org?subject=Paper%0d%0aBcc:evil@example.org",
            "mailto:author@example.org?body=line1%0aBcc:evil@example.org",
            "mailto:author@example.org?subject=tab%09here",
            "mailto:author@example.org?subject=nul%00here",
            "mailto:author@example.org?subject=del%7fhere"
        )
        for (input in rejected) {
            assertNull("Expected rejection for: $input", ExternalPdfOpener.normalizeSafeMailtoUrl(input))
        }
    }

    @Test
    fun normalizeSafeMailtoUrl_rejectsEmptyMalformedOversizedOrSmuggledLinks() {
        val rejected = listOf(
            "",
            "   ",
            "mailto:",
            "mailto:?subject=No%20recipient",
            "author@example.org",
            "mailto:author",
            "mailto:@example.org",
            "mailto:author@",
            "mailto:author @example.org",
            "mailto:author@example.org\nBcc:evil@example.org",
            "mailto:author@example.org?body=line1\r\nBcc:x@example.org",
            // A mail app percent-decodes the URI before composing its headers, so an encoded
            // newline in the address is a header injection like a raw one.
            "mailto:a%0d%0aBcc:evil@example.org",
            "mailto:a%0D%0ABcc:evil@example.org",
            "mailto:author@example.org%0ASubject:hello",
            // An encoded space in the address decodes to a space the address grammar rejects.
            "mailto:a%20@example.org",
            "mailto:author%20@example.org",
            "https://example.org/paper",
            "mailto:" + "a".repeat(2048) + "@example.org"
        )
        for (input in rejected) {
            assertNull("Expected rejection for: $input", ExternalPdfOpener.normalizeSafeMailtoUrl(input))
        }
    }
}
