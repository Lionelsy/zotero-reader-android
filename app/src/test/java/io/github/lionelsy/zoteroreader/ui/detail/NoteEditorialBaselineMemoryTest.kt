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

private val GOLDEN_SHA256: Map<String, String> = linkedMapOf(
    "01_plain_zh_locale_cn" to "f9191e58607a73c15531f470f776bf9cceec06c6973d46472c5f01f49511a547",
    "02_plain_zh_locale_us" to "42a112d47cead44027503b79f847f36e106a7291435a9970d934dbd2f143fd29",
    "03_plain_en_locale_us" to "c736fe3645629fe40a7cf9b381aa4c2ffeb816ed78b5ba6624ee78bb73bc6ca6",
    "04_plain_en_locale_cn" to "d25bf66419e962646d0e8d22eb08048e333dd45e3ad87c76fa5324940588605c",
    "05_indent_ragged_spaces_tab" to "a3c789a38f958c6bb2afda8a40416d7bea526792ef0340d709adc49209b3382e",
    "06_indent_nbsp_u3000_blank_lines" to "f753187359d0422e4a8c8b88f232f2e160b9d209766af187c8f7b2457c098361",
    "07_crlf_and_lone_cr" to "7575b6d60a03d68338d055a82e308c4ca53896b384729d716667d861fe3c36f2",
    "08_cjk_emoji_surrogate_pre_invalid_lang" to "f6ffa563e179fa5fa5f26926c002515a3949fe5cefc9e3cdd0ac58142d689c57",
    "09_keyed_inline_unavailable_missing" to "77c2a66f3fdb13df0f707852dd4cd81448cd26f98229a7afd33db2766d2956e1",
    "10_keyed_oversized_limits" to "39e903e3e8e570e7014fb5b1eb1eacc0a2364cb8208be1223e94d355bd3a1a69",
    "11_keyed_repeated_four_exact_budget" to "6d37ace839c6b99b2828d9f2e4681c284b95d24702a58878fc9f8b3231d60100",
    "12_keyed_repeated_four_tight_budget" to "146842a6e9be58ad16756bdd3044ed56568f2955a09963e2d86e5eefbc2ef99d",
    "13_keyed_thirty_two_occurrences" to "c3835d6073ae8818bcffbe71056127487213d66e9e75b1ea15b4c8ea90bf9da1",
    "14_authored_data_uri_valid" to "8e42b6e58fdbc1590329b294d2295ece65c21ae7d487057b69636907c0374f55",
    "15_authored_invalid_svg_oversized" to "ef7c7e593935d4d64c25afdaf5963b7eacca4ce115144b66269dac0195a54086",
    "16_authored_and_keyed_budget_competition" to "e96fbc57e837fc96151408460b2a4ce64ac355f63a53be4c7e4ae11ddb01e1fd",
    "17_notice_oversized_marker_midbody_zh" to "506eddf47bd0a8c0718e7576e8b352b53f4ffadcc0c5f0b1e97db31bc4c65e48",
    "18_notice_truncated_end_crlf_multiline_en" to "467e992f9e18b7b6874e15ad054a172847f87639344eb1511cb8d3a6570153e9",
    "19_notice_legacy_zh_sentences_en" to "aa38126847c46cd8c1f4fea6fe29d0fdbb04a4e294e0428799fa4dd98b9feb30",
    "20_notice_marker_legacy_extra_attr_zh" to "b3053dd4601a1114c1170c7276ed8d37db027dd7fb5bad887efc4a1049b27308",
    "21_notice_marker_only_zh" to "1eaa032594f49510755996969d11ded9b9fec6e105b30a3dfaae3d45937d9f14",
    "22_empty_note_ignores_images" to "3cd4e6c159937753c84444dc66919c3af144fafee677bfeeef38e9ca80906747",
    "23_blank_spaces_zh_locale" to "d9707bbb8b8ddeda62786c97261c91239cf18dd06b50da6fd2ab06d2b76496d1",
    "24_blank_newline_tab_nbsp_u3000" to "b32b0d00ef7a02ef44f147caf4c6a23b1d8d7c57c9bf32938543bfe18707b5b0",
    "25_oversized_exact_limit_1048576" to "f4e6fc506072ce7eaddc6356b8fc528b2d88c62384b75a19df2034d4266e1c97",
    "26_oversized_limit_plus_one_1048577" to "4ced46c31292c02530048a5d671f12acad8b6860934406175ba24b05a3d9e30e",
    "27_explicit_lang_ja" to "9547501330517ebbd90e9ec353cc464862aa1f446738ccee967bd8c156273e03",
    "28_alt_special_entities_and_overlong" to "baedf1bd19ffb2a454f3a2b1230a665f4caf6687beb98c5a5ab7c1bdfe3c4df4",
    "29_alt_1024_specials_fallback" to "2801d277082ddcfc692734ee7a37affac06c4353da8c1ee1c3ae671c55263c0c",
    "30_script_style_language_blank_lang" to "2a4a54755eb7b430dccf77ce41f81e751bb7368f31b7060a728bd2661545753f",
    "31_sample_boundary_39999_han" to "ba296067822c36ad3fa12dc74a583dccd854cc17e50fdae799fc3d50d1de1306",
    "32_sample_boundary_40000_han" to "001ed9fea5ff5fa6bbfa1ba0e5b1fe534e406755e6b100fa315c44eeac8eb3ae",
    "33_sample_boundary_40001_han" to "66ba24c947d0bfec78b1b2d77880849c88b6ae743f553bcdf24ef99339684773"
)

/**
 * Wave 2a baseline red + characterization tests for the editorial note renderer (P1-5).
 *
 * The three allocation tests (ASCII normal, ASCII notice, Chinese UTF-16 notice) fail on the
 * baseline `bccf882` renderer with the calibrated budgets: the baseline copies the whole
 * editorial document through whole-string replace/trimIndent steps and encodes each inlined
 * image into a full data URI string. The golden tests capture the exact bytes the baseline emits
 * for the documented corpus so the memory work can be proven byte-identical.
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
