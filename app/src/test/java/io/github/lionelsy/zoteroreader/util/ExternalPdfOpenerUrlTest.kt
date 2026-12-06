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
}
