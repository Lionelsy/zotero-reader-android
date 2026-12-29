package io.github.lionelsy.zoteroreader.ui.detail

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.NoteStoredNotice
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalResult
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalSource
import io.github.lionelsy.zoteroreader.domain.NoteImageMime
import io.github.lionelsy.zoteroreader.domain.NoteImageUnavailableReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

// Final budgets calibrated on JDK 17.0.21.1 OpenJDK 64-Bit Server VM (HotSpot; compact strings
// inferred on from the JDK 17 default), with the Wave 3 zh UTF-16 bound derived from these measurements.
// The ASCII budgets satisfy max(fixed, fixed*1.35) < budget < min(baseline, trimRevert, encodeRevert)*0.9:
// normal (ASCII output; zh strings produce an ASCII document): fixed=2,885,872 trimRevert=8,535,392 encodeRevert=5,648,064 baseline=15,115,752 -> 4,500,000.
// notice (English copy, ASCII output): fixed=2,890,296 trimRevert=8,540,232 encodeRevert=5,652,488 baseline=17,916,104 -> 4,500,000.
// notice (Chinese copy, UTF-16 output): fixed=8,511,456 trimRevert=25,379,664 encodeRevert=11,273,648 baseline=44,521,944.
// The UTF-16 row has no non-empty 1.35/0.9 interval (fixed*1.35=11,490,466 > encodeRevert*0.9=10,146,283),
// so it uses a separate upper bound chosen above fixed*1.35 and below trimRevert/baseline*0.9:
// 12,000,000 kills baseline and trimRevert; encodeRevert is killed by the ASCII rows above.
private const val RENDER_ALLOCATION_BUDGET_BYTES: Long = 4_500_000L
private const val NOTICE_RENDER_ALLOCATION_BUDGET_BYTES: Long = 4_500_000L
private const val ZH_NOTICE_RENDER_ALLOCATION_BUDGET_BYTES: Long = 12_000_000L

// Oxblood Gazette golden documents. Substituting the 48a5072 style block alone
// reproduced all 33 previous document hashes. Keep the entire document under test.
private val GOLDEN_SHA256: Map<String, String> = linkedMapOf(
    "01_plain_zh_locale_cn" to "f501ca3faad7fce642047de6fde72ec3680e3c9cd51d20da9a9cbad61cabbd5f",
    "02_plain_zh_locale_us" to "61d387fc96c7bd691dad5beeada4b9463d50c364ce9d3d32dca36e176830d7e1",
    "03_plain_en_locale_us" to "254848a342191b1a405e4c181f1029670638ab6d0f52847e6ee6c78ae9907c1a",
    "04_plain_en_locale_cn" to "4323636d58ca601b4d21d22f0aca431c9deef8cf77b9fa85c0f4e9432c8455ff",
    "05_indent_ragged_spaces_tab" to "78e8e95b2edbc4ec4fa4ad11e53e97c0bef50e083298568b25ff8c36ff09d697",
    "06_indent_nbsp_u3000_blank_lines" to "da7a010d9b1a8a19709f282f9d0f7933f95b8486e38607572f0f581fbf6f24e2",
    "07_crlf_and_lone_cr" to "8b764f3e284660d2b99d6227446e62cefdd1d7668679ae41b342785fe20b3b28",
    "08_cjk_emoji_surrogate_pre_invalid_lang" to "4fcd3afe9b50c0d72f9ed80e33285ef128682016f0a2c59bcc66fae9aa4bf1cb",
    "09_keyed_inline_unavailable_missing" to "e284f600d85e0ea611cc7e029c1a97471ad78258ad154fd80ec2e916ec41bb11",
    "10_keyed_oversized_limits" to "297d27d32e72bb83eefdaf052b98ce220d685ab7d7318f7238889c1c0eb9ed4c",
    "11_keyed_repeated_four_exact_budget" to "5bde946d9faf3da5759576daad625d18333f4f70cdf34da0e1ffc4b2884dcbce",
    "12_keyed_repeated_four_tight_budget" to "1e61a461f0afd498f0ebb9a2abc787fd01b94b748b855306320dd49b6328e02e",
    "13_keyed_thirty_two_occurrences" to "a23aa3a6058994ac47b0792a70d50b923adeb898c4c870afeb35dc67a16d5bc2",
    "14_authored_data_uri_valid" to "676627231103d8b45eebee50cdb98366d5555b27353d54575cd900492ee103a0",
    "15_authored_invalid_svg_oversized" to "29af824df4afc0354ad0f45f1b3f057be42a4199a552ab472566a5d1c9debe08",
    "16_authored_and_keyed_budget_competition" to "c6b52d57e8d84c94d1984e19d6c3c088fdf00ed6e77165c162a870410f59033e",
    "17_notice_oversized_marker_midbody_zh" to "c95d1948a6667827a56ccf958007970b5e5cd473ca04c6b033d14bf056843f16",
    "18_notice_truncated_end_crlf_multiline_en" to "a0a25e8a2d4565aa63512652a74611bd906503aa7bb32ae5ec9f17db1fa5c96f",
    "19_notice_legacy_zh_sentences_en" to "6fc7a3bf70c1dfa01d6d34b4f6d8c770cf02c2f146be2958d818d9dc92e3f888",
    "20_notice_marker_legacy_extra_attr_zh" to "22c694d92e1f8284aacc24c1581d9f79561998622da4d5cdd3a89933f18a400e",
    "21_notice_marker_only_zh" to "73e33b9f254814fcb03b2caaacd9ec69e4068f28afce0026b5518a858bb43ab9",
    "22_empty_note_ignores_images" to "e9eb77b757fdc0b2a06edc7fc1c9e19946a5c65f9a35e41a9debf6d9a0afa7f4",
    "23_blank_spaces_zh_locale" to "54a4a0ad6c2fc04051737b65500fe723bfa7eb5e83764ad7f546742c3168d938",
    "24_blank_newline_tab_nbsp_u3000" to "25beba4cbd76701d41fee67bfdab5d7fe84d474cc304c5726f478cca7ce15d89",
    "25_oversized_exact_limit_1048576" to "7cf9be570890d0c7b6728e640522c3ab5624564b7f22403a71d0a05bcaecd5b8",
    "26_oversized_limit_plus_one_1048577" to "92b84bd0514e0a1e4862cd00ea93fd659d86a17887df7ebe27b96e1b346ecc87",
    "27_explicit_lang_ja" to "5dcdbf4cd2a7f3c0855ba0cc9fd841e279cb2b58c0df2f35a145d52850f547ac",
    "28_alt_special_entities_and_overlong" to "8c449fb2744b1ce1ae3428e13da070ece48fc2a124ff2e8d4b94cf600adaee11",
    "29_alt_1024_specials_fallback" to "29a4cdf7ba625684c49dbdaec3609d26d4d39d445e3047fec1a462c0b4b791a1",
    "30_script_style_language_blank_lang" to "61c0a5aa7bf779033432ba0f30c6bcab5c06eec2e7b01b67f05d9683959b8d08",
    "31_sample_boundary_39999_han" to "20792c513a359d22c21072ce780893666d40161c284ec671c8f64b15842fa0ee",
    "32_sample_boundary_40000_han" to "6241398d315400f8f82d6f4365feeba55888fc8cd3fb90d17b6457837a2f102d",
    "33_sample_boundary_40001_han" to "4479775a0c609d2e813b3310c2d8ddf1f911c89d74ee2fae25678f02885a4e54"
)

/**
 * Wave 2a baseline red + characterization tests for the editorial note renderer (P1-5).
 *
 * The three allocation tests (ASCII normal, ASCII notice, Chinese UTF-16 notice) fail on the
 * baseline `bccf882` renderer with the calibrated budgets: the baseline copies the whole
 * editorial document through whole-string replace/trimIndent steps and encodes each inlined
 * image into a full data URI string. Golden checks cover the current complete HTML, including CSS, for the documented corpus.
 */
class NoteEditorialBaselineMemoryTest {

    // ==== BEGIN SHARED GOLDEN + MEASUREMENT BLOCK: keep verbatim identical in both test files ====
    private val zhStrings = ResourceFileAppStrings()
    private val enStrings = EnglishTestStrings()

    private data class GoldenCase(
        val name: String,
        val rawHtml: String,
        val isDarkTheme: Boolean,
        val isCompactPreview: Boolean,
        val usePaperBackground: Boolean,
        val documentLanguage: String? = null,
        val systemLocale: Locale = Locale.US,
        val strings: AppStrings,
        val inlineImages: Map<String, NoteImageLocalResult> = emptyMap(),
        val imageLimits: NoteImageInlineLimits = NoteImageInlineLimits()
    )

    private fun renderGolden(c: GoldenCase): String = buildEditorialNoteHtml(
        rawHtml = c.rawHtml,
        isDarkTheme = c.isDarkTheme,
        isCompactPreview = c.isCompactPreview,
        usePaperBackground = c.usePaperBackground,
        documentLanguage = c.documentLanguage,
        systemLocale = c.systemLocale,
        strings = c.strings,
        inlineImages = c.inlineImages,
        imageLimits = c.imageLimits
    )

    private fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun pngHeader(width: Int, height: Int): ByteArray {
        val header = ByteArray(33)
        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A).copyInto(header, 0)
        header[11] = 13
        header[12] = 'I'.code.toByte()
        header[13] = 'H'.code.toByte()
        header[14] = 'D'.code.toByte()
        header[15] = 'R'.code.toByte()
        header[16] = (width ushr 24).toByte()
        header[17] = (width ushr 16).toByte()
        header[18] = (width ushr 8).toByte()
        header[19] = width.toByte()
        header[20] = (height ushr 24).toByte()
        header[21] = (height ushr 16).toByte()
        header[22] = (height ushr 8).toByte()
        header[23] = height.toByte()
        return header
    }

    private fun pngBytes(width: Int, height: Int, extraBytes: Int = 0): ByteArray =
        pngHeader(width, height) + ByteArray(extraBytes)

    private fun available(
        key: String,
        bytes: ByteArray,
        width: Int,
        height: Int,
        mimeType: NoteImageMime = NoteImageMime.PNG
    ): NoteImageLocalResult.Available = NoteImageLocalResult.Available(
        attachmentKey = key,
        source = NoteImageLocalSource.DIRECT_MIRROR,
        mimeType = mimeType,
        bytes = bytes,
        width = width,
        height = height
    )

    private fun base64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    private fun occurrences(text: String, needle: String): Int {
        if (needle.isEmpty()) return 0
        var count = 0
        var index = text.indexOf(needle)
        while (index >= 0) {
            count++
            index = text.indexOf(needle, index + needle.length)
        }
        return count
    }

    private fun oversizedBoundaryRaw(targetChars: Int): String {
        val base = "<script>中文脚本</script><style>body{color:red}</style><p>english</p>"
        val raw = base + "a".repeat(targetChars - base.length)
        assertEquals("oversized boundary raw length", targetChars.toLong(), raw.length.toLong())
        return raw
    }

    private fun sampleBoundaryRaw(hanCount: Int): String =
        "<p>" + "汉".repeat(hanCount) + "</p><p>english tail after the sample boundary</p>"

    private fun goldenAltHtml(): String = listOf(
        "<p>alts</p>",
        "<img alt='single \"quote\" literal & raw' data-attachment-key=\"ALTK0001\">",
        "<img alt=\"amp &amp; entity &quot;q&quot; and &#34;n&#34;\" data-attachment-key=\"ALTK0002\">",
        "<img alt=\"lt < gt > and apos ' ok\" data-attachment-key=\"ALTK0003\">",
        "<img alt=\"line one\nline two\" data-attachment-key=\"ALTK0004\">",
        "<img alt=\"" + "z".repeat(1025) + "\" data-attachment-key=\"ALTK0005\">"
    ).joinToString("\n")

    private fun goldenMaxAltHtml(): String = listOf(
        "<p>max alts</p>",
        "<img alt=\"" + "<".repeat(1024) + "\" data-attachment-key=\"MAXK0001\">",
        "<img alt=\"" + "&quot;".repeat(1024) + "\" data-attachment-key=\"MAXK0002\">",
        "<img alt=\"" + "&amp;".repeat(1024) + "\" data-attachment-key=\"MAXK0003\">"
    ).joinToString("")

    private fun goldenCases(): List<GoldenCase> {
        val singlePng = pngBytes(1, 1)
        val twoByTwoWithTail = pngBytes(2, 2, 8)
        val keyAInline = mapOf("KEYA0001" to available("KEYA0001", singlePng, 1, 1))
        val repeatedImage = "<img alt=\"pic\" data-attachment-key=\"KEYA0001\">"
        val fourImages = repeatedImage.repeat(4)
        val legacyNoticesHtml =
            "<p><em>（部分超大内嵌图片已省略以保障移动端稳定显示）</em></p>\n" +
                "<p>Body</p>\n" +
                "<p><em>（笔记内容过大，已安全截断尾部以保障移动端稳定显示）</em></p>"
        val legacyTruncatedHtml =
            "<p><em>（笔记内容过大，已安全截断尾部以保障移动端稳定显示）</em></p>"
        val svgBase64 = base64("<svg xmlns=\"http://www.w3.org/2000/svg\"></svg>".toByteArray(Charsets.UTF_8))
        val gifSignatureBase64 = base64("GIF89a".toByteArray(Charsets.US_ASCII))

        return listOf(
            GoldenCase(
                name = "01_plain_zh_locale_cn",
                rawHtml = "<p>Hello</p>",
                isDarkTheme = false,
                isCompactPreview = false,
                usePaperBackground = true,
                systemLocale = Locale.CHINA,
                strings = zhStrings
            ),
            GoldenCase(
                name = "02_plain_zh_locale_us",
                rawHtml = "<p>Hello</p>",
                isDarkTheme = true,
                isCompactPreview = false,
                usePaperBackground = false,
                systemLocale = Locale.US,
                strings = zhStrings
            ),
            GoldenCase(
                name = "03_plain_en_locale_us",
                rawHtml = "<p>Hello</p>",
                isDarkTheme = false,
                isCompactPreview = true,
                usePaperBackground = false,
                systemLocale = Locale.US,
                strings = enStrings
            ),
            GoldenCase(
                name = "04_plain_en_locale_cn",
                rawHtml = "<p>Hello</p>",
                isDarkTheme = true,
                isCompactPreview = true,
                usePaperBackground = true,
                systemLocale = Locale.CHINA,
                strings = enStrings
            ),
            GoldenCase(
                name = "05_indent_ragged_spaces_tab",
                rawHtml = "zero\n  two\n    four\n        eight\n            twelve\n\ttabbed\n" +
                    "a\n   \n b\na\n\t\n b",
                isDarkTheme = false,
                isCompactPreview = false,
                usePaperBackground = false,
                systemLocale = Locale.US,
                strings = zhStrings
            ),
            GoldenCase(
                name = "06_indent_nbsp_u3000_blank_lines",
                rawHtml = "\u00A0a\n\u3000b\n   \n b",
                isDarkTheme = false,
                isCompactPreview = true,
                usePaperBackground = true,
                systemLocale = Locale.US,
                strings = enStrings
            ),
            GoldenCase(
                name = "07_crlf_and_lone_cr",
                rawHtml = "<p>first</p>\r\n  <p>second</p>\r<pre>third\nfourth</pre>",
                isDarkTheme = true,
                isCompactPreview = false,
                usePaperBackground = true,
                systemLocale = Locale.US,
                strings = zhStrings
            ),
            GoldenCase(
                name = "08_cjk_emoji_surrogate_pre_invalid_lang",
                rawHtml = "<p>中文笔记 😀 𠮷</p>\r\n<pre><code>第一行\n第二行 😀\n  third</code></pre>",
                isDarkTheme = false,
                isCompactPreview = false,
                usePaperBackground = true,
                documentLanguage = "bad\" onclick",
                systemLocale = Locale.US,
                strings = zhStrings
            ),
            GoldenCase(
                name = "09_keyed_inline_unavailable_missing",
                rawHtml = "<p>images</p>" +
                    "<img alt=\"inline\" data-attachment-key=\"KEYA0001\">" +
                    "<img alt=\"gone\" data-attachment-key=\"DOWNKEY1\">" +
                    "<img alt=\"miss\" data-attachment-key=\"MISSKEY1\">",
                isDarkTheme = true,
                isCompactPreview = true,
                usePaperBackground = false,
                systemLocale = Locale.US,
                strings = zhStrings,
                inlineImages = mapOf(
                    "KEYA0001" to available("KEYA0001", singlePng, 1, 1),
                    "DOWNKEY1" to NoteImageLocalResult.Unavailable(
                        attachmentKey = "DOWNKEY1",
                        reason = NoteImageUnavailableReason.LOCAL_FILE_NOT_FOUND
                    )
                )
            ),
            GoldenCase(
                name = "10_keyed_oversized_limits",
                rawHtml = "<img alt=\"bytebig\" data-attachment-key=\"BIGBYTES\">" +
                    "<img alt=\"pixbig\" data-attachment-key=\"BIGPIXEL\">" +
                    "<img alt=\"good\" data-attachment-key=\"GOODKEY1\">",
                isDarkTheme = false,
                isCompactPreview = false,
                usePaperBackground = false,
                systemLocale = Locale.US,
                strings = enStrings,
                inlineImages = mapOf(
                    "BIGBYTES" to available("BIGBYTES", pngBytes(1, 1, 40), 1, 1),
                    "BIGPIXEL" to available("BIGPIXEL", pngBytes(5, 5), 5, 5),
                    "GOODKEY1" to available("GOODKEY1", singlePng, 1, 1)
                ),
                imageLimits = NoteImageInlineLimits(
                    maxBytesPerImage = 40L,
                    maxTotalBytes = 1000L,
                    maxPixelsPerImage = 16L,
                    maxTotalPixels = 1000L,
                    maxImages = 10
                )
            ),
            GoldenCase(
                name = "11_keyed_repeated_four_exact_budget",
                rawHtml = "<p>four</p>" + fourImages,
                isDarkTheme = false,
                isCompactPreview = true,
                usePaperBackground = true,
                systemLocale = Locale.US,
                strings = zhStrings,
                inlineImages = keyAInline,
                imageLimits = NoteImageInlineLimits(
                    maxBytesPerImage = 100L,
                    maxTotalBytes = 132L,
                    maxPixelsPerImage = 100L,
                    maxTotalPixels = 100L,
                    maxImages = 10
                )
            ),
            GoldenCase(
                name = "12_keyed_repeated_four_tight_budget",
                rawHtml = "<p>four</p>" + fourImages,
                isDarkTheme = true,
                isCompactPreview = false,
                usePaperBackground = false,
                systemLocale = Locale.US,
                strings = enStrings,
                inlineImages = keyAInline,
                imageLimits = NoteImageInlineLimits(
                    maxBytesPerImage = 100L,
                    maxTotalBytes = 131L,
                    maxPixelsPerImage = 100L,
                    maxTotalPixels = 100L,
                    maxImages = 10
                )
            ),
            GoldenCase(
                name = "13_keyed_thirty_two_occurrences",
                rawHtml = "<p>many</p>" + repeatedImage.repeat(32),
                isDarkTheme = false,
                isCompactPreview = false,
                usePaperBackground = true,
                systemLocale = Locale.US,
                strings = zhStrings,
                inlineImages = keyAInline
            ),
            GoldenCase(
                name = "14_authored_data_uri_valid",
                rawHtml = "<p>authored</p>" +
                    "<img alt=\"inline\" src=\"data:image/png;base64,${base64(twoByTwoWithTail)}\">",
                isDarkTheme = true,
                isCompactPreview = true,
                usePaperBackground = true,
                systemLocale = Locale.US,
                strings = enStrings
            ),
            GoldenCase(
                name = "15_authored_invalid_svg_oversized",
                rawHtml = "<p>authored rejects</p>" +
                    "<img alt=\"svg\" src=\"data:image/svg+xml;base64,$svgBase64\">" +
                    "<img alt=\"badb64\" src=\"data:image/png;base64,***\">" +
                    "<img alt=\"gifas\" src=\"data:image/png;base64,$gifSignatureBase64\">" +
                    "<img alt=\"big\" src=\"data:image/png;base64,${base64(pngBytes(1, 1, 40))}\">" +
                    "<img alt=\"pix\" src=\"data:image/png;base64,${base64(pngBytes(5, 5))}\">",
                isDarkTheme = false,
                isCompactPreview = true,
                usePaperBackground = false,
                systemLocale = Locale.US,
                strings = zhStrings,
                imageLimits = NoteImageInlineLimits(
                    maxBytesPerImage = 40L,
                    maxTotalBytes = 1000L,
                    maxPixelsPerImage = 16L,
                    maxTotalPixels = 1000L,
                    maxImages = 10
                )
            ),
            GoldenCase(
                name = "16_authored_and_keyed_budget_competition",
                rawHtml = "<img alt=\"author\" src=\"data:image/png;base64,${base64(singlePng)}\">" +
                    "<img alt=\"keyed\" data-attachment-key=\"KEYA0001\">",
                isDarkTheme = true,
                isCompactPreview = false,
                usePaperBackground = false,
                systemLocale = Locale.US,
                strings = zhStrings,
                inlineImages = mapOf("KEYA0001" to available("KEYA0001", pngBytes(1, 1, 8), 1, 1)),
                imageLimits = NoteImageInlineLimits(
                    maxBytesPerImage = 100L,
                    maxTotalBytes = 60L,
                    maxPixelsPerImage = 100L,
                    maxTotalPixels = 100L,
                    maxImages = 10
                )
            ),
            GoldenCase(
                name = "17_notice_oversized_marker_midbody_zh",
                rawHtml = "<p>before</p>" + NoteStoredNotice.OVERSIZED_INLINE_IMAGES_MARKER + "<p>after</p>",
                isDarkTheme = false,
                isCompactPreview = false,
                usePaperBackground = true,
                systemLocale = Locale.US,
                strings = zhStrings
            ),
            GoldenCase(
                name = "18_notice_truncated_end_crlf_multiline_en",
                rawHtml = "<p>line one</p>\r\n  <p>line two</p>\r\n" + NoteStoredNotice.TRUNCATED_END_MARKER,
                isDarkTheme = true,
                isCompactPreview = false,
                usePaperBackground = true,
                systemLocale = Locale.US,
                strings = enStrings
            ),
            GoldenCase(
                name = "19_notice_legacy_zh_sentences_en",
                rawHtml = legacyNoticesHtml,
                isDarkTheme = false,
                isCompactPreview = false,
                usePaperBackground = false,
                systemLocale = Locale.US,
                strings = enStrings
            ),
            GoldenCase(
                name = "20_notice_marker_legacy_extra_attr_zh",
                rawHtml = NoteStoredNotice.OVERSIZED_INLINE_IMAGES_MARKER + "\n" +
                    legacyTruncatedHtml + "\n<p>body</p>\n" +
                    NoteStoredNotice.TRUNCATED_END_MARKER +
                    "<p data-zoterood-note-notice=\"truncated-end\" class=\"notice\"></p>" +
                    "<p data-zoterood-note-notice=\"truncated-end\" data-x=\"1\">" +
                    NoteStoredNotice.OVERSIZED_INLINE_IMAGES_MARKER,
                isDarkTheme = false,
                isCompactPreview = true,
                usePaperBackground = false,
                systemLocale = Locale.US,
                strings = zhStrings
            ),
            GoldenCase(
                name = "21_notice_marker_only_zh",
                rawHtml = NoteStoredNotice.OVERSIZED_INLINE_IMAGES_MARKER,
                isDarkTheme = false,
                isCompactPreview = true,
                usePaperBackground = true,
                systemLocale = Locale.US,
                strings = zhStrings
            ),
            GoldenCase(
                name = "22_empty_note_ignores_images",
                rawHtml = "",
                isDarkTheme = false,
                isCompactPreview = false,
                usePaperBackground = false,
                systemLocale = Locale.US,
                strings = enStrings,
                inlineImages = keyAInline
            ),
            GoldenCase(
                name = "23_blank_spaces_zh_locale",
                rawHtml = "   ",
                isDarkTheme = false,
                isCompactPreview = false,
                usePaperBackground = true,
                systemLocale = Locale.CHINA,
                strings = zhStrings
            ),
            GoldenCase(
                name = "24_blank_newline_tab_nbsp_u3000",
                rawHtml = "\n\t \u00A0\u3000",
                isDarkTheme = true,
                isCompactPreview = true,
                usePaperBackground = true,
                systemLocale = Locale.US,
                strings = zhStrings
            ),
            GoldenCase(
                name = "25_oversized_exact_limit_1048576",
                rawHtml = oversizedBoundaryRaw(1_048_576),
                isDarkTheme = false,
                isCompactPreview = false,
                usePaperBackground = false,
                systemLocale = Locale.US,
                strings = zhStrings
            ),
            GoldenCase(
                name = "26_oversized_limit_plus_one_1048577",
                rawHtml = oversizedBoundaryRaw(1_048_577),
                isDarkTheme = true,
                isCompactPreview = false,
                usePaperBackground = true,
                systemLocale = Locale.US,
                strings = enStrings
            ),
            GoldenCase(
                name = "27_explicit_lang_ja",
                rawHtml = "<p>Bonjour tout le monde.</p>",
                isDarkTheme = false,
                isCompactPreview = true,
                usePaperBackground = false,
                documentLanguage = "ja",
                systemLocale = Locale.US,
                strings = zhStrings
            ),
            GoldenCase(
                name = "28_alt_special_entities_and_overlong",
                rawHtml = goldenAltHtml(),
                isDarkTheme = false,
                isCompactPreview = false,
                usePaperBackground = true,
                systemLocale = Locale.US,
                strings = enStrings
            ),
            GoldenCase(
                name = "29_alt_1024_specials_fallback",
                rawHtml = goldenMaxAltHtml(),
                isDarkTheme = true,
                isCompactPreview = true,
                usePaperBackground = false,
                systemLocale = Locale.US,
                strings = zhStrings,
                inlineImages = emptyMap()
            ),
            GoldenCase(
                name = "30_script_style_language_blank_lang",
                rawHtml = "<script>中文中文中文中文</script><style>中文中文中文</style><p>Hello world.</p>",
                isDarkTheme = false,
                isCompactPreview = false,
                usePaperBackground = false,
                documentLanguage = "   ",
                systemLocale = Locale.CHINA,
                strings = enStrings
            ),
            GoldenCase(
                name = "31_sample_boundary_39999_han",
                rawHtml = sampleBoundaryRaw(39_999),
                isDarkTheme = false,
                isCompactPreview = false,
                usePaperBackground = true,
                systemLocale = Locale.US,
                strings = zhStrings
            ),
            GoldenCase(
                name = "32_sample_boundary_40000_han",
                rawHtml = sampleBoundaryRaw(40_000),
                isDarkTheme = true,
                isCompactPreview = false,
                usePaperBackground = false,
                systemLocale = Locale.US,
                strings = zhStrings
            ),
            GoldenCase(
                name = "33_sample_boundary_40001_han",
                rawHtml = sampleBoundaryRaw(40_001),
                isDarkTheme = false,
                isCompactPreview = true,
                usePaperBackground = true,
                systemLocale = Locale.US,
                strings = zhStrings
            )
        )
    }

    private data class RenderMeasurement(
        val html: String,
        val allocated: Long
    )

    private fun largeKeyedImages(): Map<String, NoteImageLocalResult> {
        val bytes = pngHeader(1, 1) + ByteArray(262_144 - 33)
        return mapOf(
            "KEYA0001" to NoteImageLocalResult.Available(
                attachmentKey = "KEYA0001",
                source = NoteImageLocalSource.DIRECT_MIRROR,
                mimeType = NoteImageMime.PNG,
                bytes = bytes,
                width = 1,
                height = 1
            )
        )
    }

    private fun largeKeyedRawHtml(withStoredNotice: Boolean): String =
        (if (withStoredNotice) NoteStoredNotice.OVERSIZED_INLINE_IMAGES_MARKER else "") +
            "<p>hello</p>" +
            "<img alt=\"pic\" data-attachment-key=\"KEYA0001\">".repeat(4)

    /**
     * Reflective access to the host JVM's HotSpot per-thread allocation counter.
     *
     * `java.lang.management` is not part of the Android unit-test compile classpath, so the
     * measurement goes through reflection against the real JDK that runs the unit tests.
     * Returns null when the host JVM does not support thread allocation accounting.
     */
    private class HostThreadAllocation(
        private val bean: Any,
        private val getter: java.lang.reflect.Method
    ) {
        fun allocatedBytes(threadId: Long): Long =
            (getter.invoke(bean, threadId) as Number).toLong()
    }

    private fun hostThreadAllocation(): HostThreadAllocation? = try {
        val factory = Class.forName("java.lang.management.ManagementFactory")
        val comSunMx = Class.forName("com.sun.management.ThreadMXBean")
        val bean = factory.getMethod("getThreadMXBean").invoke(null)
        if (bean == null || !comSunMx.isInstance(bean)) {
            null
        } else {
            val supported =
                comSunMx.getMethod("isThreadAllocatedMemorySupported").invoke(bean) as Boolean
            val enabled =
                comSunMx.getMethod("isThreadAllocatedMemoryEnabled").invoke(bean) as Boolean
            if (!supported || !enabled) {
                null
            } else {
                HostThreadAllocation(
                    bean,
                    comSunMx.getMethod("getThreadAllocatedBytes", java.lang.Long.TYPE)
                )
            }
        }
    } catch (_: Exception) {
        null
    }

    /** Diagnostic environment snapshot for the fail-closed allocation measurement path. */
    private fun threadAllocationAvailability(): String = try {
        val factory = Class.forName("java.lang.management.ManagementFactory")
        val comSunMx = Class.forName("com.sun.management.ThreadMXBean")
        val bean = factory.getMethod("getThreadMXBean").invoke(null)
        if (bean == null) {
            "bean=null"
        } else if (!comSunMx.isInstance(bean)) {
            "bean=${bean.javaClass.name}"
        } else {
            val supported = comSunMx.getMethod("isThreadAllocatedMemorySupported").invoke(bean)
            val enabled = comSunMx.getMethod("isThreadAllocatedMemoryEnabled").invoke(bean)
            "isThreadAllocatedMemorySupported=$supported, isThreadAllocatedMemoryEnabled=$enabled"
        }
    } catch (e: Exception) {
        "probe=${e.javaClass.simpleName}"
    }

    private fun threadAllocationUnavailableMessage(): String =
        "HotSpot ThreadMXBean thread allocation required for allocation budget tests but unavailable " +
            "(java.vm.name=${System.getProperty("java.vm.name")}, " +
            "java.version=${System.getProperty("java.version")}, " +
            "java.vm.version=${System.getProperty("java.vm.version")}, " +
            "${threadAllocationAvailability()}); failing explicitly instead of skipping, as required by " +
            "the allocation-guard contract (alternative structural tests still run, but the whole-document " +
            "trim/template rollbacks have no behavioral red test on this JVM)"

    private fun measureRender(
        rawHtml: String,
        images: Map<String, NoteImageLocalResult>,
        strings: AppStrings = zhStrings
    ): RenderMeasurement {
        fun renderOnce(): String = buildEditorialNoteHtml(
            rawHtml = rawHtml,
            isDarkTheme = false,
            isCompactPreview = false,
            usePaperBackground = false,
            systemLocale = Locale.US,
            strings = strings,
            inlineImages = images
        )
        val mx = hostThreadAllocation()
            ?: throw AssertionError(threadAllocationUnavailableMessage())
        val failure = AtomicReference<Throwable?>()
        val htmlRef = AtomicReference<String>()
        val allocatedRef = AtomicLong(Long.MIN_VALUE)
        val worker = Thread {
            try {
                // Same-thread warm-up: one unmeasured render on the measuring thread.
                renderOnce()
                val before = mx.allocatedBytes(Thread.currentThread().id)
                val html = renderOnce()
                val after = mx.allocatedBytes(Thread.currentThread().id)
                htmlRef.set(html)
                allocatedRef.set(after - before)
            } catch (t: Throwable) {
                failure.set(t)
            }
        }
        worker.name = "note-editorial-allocation-probe"
        worker.start()
        worker.join(60_000L)
        if (worker.isAlive) {
            worker.interrupt()
            throw AssertionError("render thread did not finish within 60s")
        }
        failure.get()?.let { throw AssertionError("render thread failed", it) }
        val html = htmlRef.get() ?: throw AssertionError("render thread produced no HTML")
        return RenderMeasurement(html, allocatedRef.get())
    }
    // ==== END SHARED GOLDEN + MEASUREMENT BLOCK ====

    private fun renderPlain(raw: String): String = buildEditorialNoteHtml(
        rawHtml = raw,
        isDarkTheme = false,
        isCompactPreview = false,
        usePaperBackground = false,
        systemLocale = Locale.US,
        strings = zhStrings
    )

    @Test
    fun largeKeyedRenderStaysWithinAllocationBudget() {
        val images = largeKeyedImages()
        val rawHtml = largeKeyedRawHtml(withStoredNotice = false)
        val result = measureRender(rawHtml, images)
        val allocated = result.allocated
        val html = result.html
        assertEquals("data:image/png;base64, occurrence count", 4, occurrences(html, "data:image/png;base64,"))
        assertTrue(
            "allocated=$allocated budget=$RENDER_ALLOCATION_BUDGET_BYTES htmlLen=${html.length}",
            allocated <= RENDER_ALLOCATION_BUDGET_BYTES
        )
        assertTrue(html.contains("hello"))
    }

    @Test
    fun largeKeyedRenderWithStoredNoticeStaysWithinAllocationBudget() {
        val images = largeKeyedImages()
        val rawHtml = largeKeyedRawHtml(withStoredNotice = true)
        // ASCII notice copy keeps the measured allocation about the renderer's copies (the fused
        // localising sink vs whole-string replace), not JDK compact-string UTF-16 inflation.
        // The default Chinese copy has its own upper bound in the test below.
        val result = measureRender(rawHtml, images, enStrings)
        val allocated = result.allocated
        val html = result.html
        assertTrue(
            html.contains(escapeHtml(enStrings[R.string.reader_note_oversized_inline_images_notice]))
        )
        assertEquals("data:image/png;base64, occurrence count", 4, occurrences(html, "data:image/png;base64,"))
        assertTrue(
            "allocated=$allocated budget=$NOTICE_RENDER_ALLOCATION_BUDGET_BYTES htmlLen=${html.length}",
            allocated <= NOTICE_RENDER_ALLOCATION_BUDGET_BYTES
        )
        assertTrue(html.contains("hello"))
    }

    @Test
    fun largeKeyedRenderWithChineseStoredNoticeStaysWithinZhAllocationBudget() {
        val images = largeKeyedImages()
        val rawHtml = largeKeyedRawHtml(withStoredNotice = true)
        // Default Chinese notice copy switches the pre-sized builder to UTF-16; this row bounds
        // that path separately with the calibrated budget and kills baseline / trimIndent rollback.
        val result = measureRender(rawHtml, images, zhStrings)
        val allocated = result.allocated
        val html = result.html
        assertTrue(
            html.contains(escapeHtml(zhStrings[R.string.reader_note_oversized_inline_images_notice]))
        )
        assertEquals("data:image/png;base64, occurrence count", 4, occurrences(html, "data:image/png;base64,"))
        assertTrue(
            "allocated=$allocated budget=$ZH_NOTICE_RENDER_ALLOCATION_BUDGET_BYTES htmlLen=${html.length}",
            allocated <= ZH_NOTICE_RENDER_ALLOCATION_BUDGET_BYTES
        )
        assertTrue(html.contains("hello"))
    }

    @Test
    fun editorialDocumentMatchesCapturedBaselineHashes() {
        val cases = goldenCases()
        assertEquals("golden case count", cases.size, GOLDEN_SHA256.size)
        assertEquals("golden case names", cases.map { it.name }.toSet(), GOLDEN_SHA256.keys)
        for (c in cases) {
            val actual = sha256Hex(renderGolden(c))
            assertEquals("golden hash mismatch: ${c.name}", GOLDEN_SHA256[c.name], actual)
        }
    }

    @Test
    fun multilineBodyKeepsWholeDocumentTrimIndentSemantics() {
        assertTrue(renderPlain("<p>a</p>").startsWith("<!DOCTYPE html>"))
        assertTrue(renderPlain("<p>a</p>\n<p>b</p>").startsWith("        <!DOCTYPE html>"))
        assertNotEquals(renderPlain("<p>a</p>"), renderPlain(" <p>a</p>"))
    }
}
