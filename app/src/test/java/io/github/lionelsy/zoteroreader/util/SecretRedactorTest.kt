package io.github.lionelsy.zoteroreader.util

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SecretRedactorTest {

    @After
    fun tearDown() {
        SafeCrashRecorder.clearBreadcrumbsForTest()
    }

    @Test
    fun redactText_redactsSafContentUriAfterDeniedPrefix() {
        assertEquals(
            "denied: [REDACTED_PATH]",
            SecretRedactor.redactText(
                "denied: content://com.android.externalstorage.documents/tree/primary%3AZotero"
            )
        )
    }

    @Test
    fun redactText_redactsSafDocumentAndFileProviderUrisAsWholePath() {
        val inputs = listOf(
            "content://com.android.externalstorage.documents/document/primary%3AZotero%2Fstorage%2FAB12CD34%2Fpaper.pdf",
            "content://io.github.lionelsy.zoteroreader.fileprovider/pdf_cache/AB12CD34/Attention%20Is%20All%20You%20Need.pdf"
        )
        for (input in inputs) {
            val redacted = SecretRedactor.redactText(input)
            assertEquals("[REDACTED_PATH]", redacted)
            assertFalse(redacted.contains("com.android.externalstorage"))
            assertFalse(redacted.contains("Zotero"))
            assertFalse(redacted.contains("AB12CD34"))
            assertFalse(redacted.contains("Attention"))
            assertFalse(redacted.contains("[REDACTED_PATH]]"))
        }
    }

    @Test
    fun redactText_redactsRemovableStorageAndMntPaths() {
        assertEquals(
            "[REDACTED_PATH]",
            SecretRedactor.redactText(
                "/storage/1A2B-3C4D/Zotero/storage/AB12CD34/Attention Is All You Need.pdf"
            )
        )
        assertEquals(
            "[REDACTED_PATH]",
            SecretRedactor.redactText("/mnt/media_rw/1A2B-3C4D/Download/private_notes.pdf")
        )
        assertEquals(
            "[REDACTED_PATH]",
            SecretRedactor.redactText("/mnt/user/0/Zotero/storage/KEY1/paper.pdf")
        )
    }

    @Test
    fun redactText_redactsExternalStoragePathWithSpacesAsWholePath() {
        val redacted = SecretRedactor.redactText(
            "/storage/emulated/0/Download/Attention Is All You Need.pdf"
        )
        assertEquals("[REDACTED_PATH]", redacted)
        assertFalse(redacted.contains("Is All You Need.pdf"))
    }

    @Test
    fun redactText_redactsOneDriveRelativePathsWithoutLeftoverPrefix() {
        val defaultBase = "Zotero/storage/AB12CD34/Attention Is All You Need.pdf"
        val defaultBaseRedacted = SecretRedactor.redactText(defaultBase)
        assertEquals("[REDACTED_PATH]", defaultBaseRedacted)
        assertFalse(defaultBaseRedacted.contains("Zotero[REDACTED_PATH]"))

        val customBase = "Library/Zotero/storage/KEY1/Private Thesis.pdf"
        val customBaseRedacted = SecretRedactor.redactText(customBase)
        assertEquals("[REDACTED_PATH]", customBaseRedacted)
        assertFalse(customBaseRedacted.contains("Library/Zotero[REDACTED_PATH]"))
        assertFalse(customBaseRedacted.contains("Zotero[REDACTED_PATH]"))

        assertEquals(
            "[REDACTED_PATH]",
            SecretRedactor.redactText("Zotero/storage/KEY1/论文 标题.pdf")
        )
        assertEquals(
            "[REDACTED_PATH]",
            SecretRedactor.redactText(
                "Zotero/storage/KEY1/Attention%20Is%20All%20You%20Need.pdf"
            )
        )

        val nonAsciiPrefix = SecretRedactor.redactText("/我的/storage/KEY/file.pdf")
        assertTrue(nonAsciiPrefix.contains("[REDACTED_PATH]"))
        assertFalse(nonAsciiPrefix.contains("KEY"))
        assertFalse(nonAsciiPrefix.contains("file.pdf"))
    }

    @Test
    fun redactText_redactsOneDriveGraphUrlsAndKeepsChildrenSuffix() {
        val graphUrl =
            "https://graph.microsoft.com/v1.0/me/drive/root:/" +
                "Zotero/storage/AB12CD34/Attention%20Is%20All%20You%20Need.pdf"
        val expected = "https://graph.microsoft.com/v1.0/me/drive/root:/[REDACTED_PATH]"

        val redacted = SecretRedactor.redactText(graphUrl)
        assertEquals(expected, redacted)
        assertFalse(redacted.contains("Zotero"))
        assertFalse(redacted.contains("AB12CD34"))
        assertFalse(redacted.contains("Attention"))

        val childrenUrl = "$graphUrl:/children"
        val childrenRedacted = SecretRedactor.redactText(childrenUrl)
        assertEquals("$expected:/children", childrenRedacted)
        assertTrue(childrenRedacted.contains(":/children"))
        assertFalse(childrenRedacted.contains("Zotero"))
        assertFalse(childrenRedacted.contains("AB12CD34"))
        assertFalse(childrenRedacted.contains("Attention"))
    }

    @Test
    fun redactText_isIdempotentAcrossUriPathAndCombinedInputs() {
        val graphUrl =
            "https://graph.microsoft.com/v1.0/me/drive/root:/" +
                "Zotero/storage/AB12CD34/Attention%20Is%20All%20You%20Need.pdf"
        val combined =
            "saf denied: content://com.android.externalstorage.documents/tree/primary%3AZotero; " +
                "drive $graphUrl; " +
                "local /storage/1A2B-3C4D/Zotero/storage/AB12CD34/Attention Is All You Need.pdf; " +
                "relative Zotero/storage/AB12CD34/Attention Is All You Need.pdf; " +
                "emu /storage/emulated/0/Download/Attention Is All You Need.pdf"
        val inputs = listOf(
            "denied: content://com.android.externalstorage.documents/tree/primary%3AZotero",
            "/storage/1A2B-3C4D/Zotero/storage/AB12CD34/Attention Is All You Need.pdf",
            "/mnt/media_rw/1A2B-3C4D/Download/private_notes.pdf",
            "/mnt/user/0/Zotero/storage/KEY1/paper.pdf",
            "/storage/emulated/0/Download/Attention Is All You Need.pdf",
            "Zotero/storage/AB12CD34/Attention Is All You Need.pdf",
            "Library/Zotero/storage/KEY1/Private Thesis.pdf",
            "Zotero/storage/KEY1/论文 标题.pdf",
            "Zotero/storage/KEY1/Attention%20Is%20All%20You%20Need.pdf",
            graphUrl,
            combined
        )
        for (input in inputs) {
            val once = SecretRedactor.redactText(input)
            val twice = SecretRedactor.redactText(once)
            assertEquals("Redaction must be idempotent for: $input", once, twice)
            assertFalse(
                "First pass must not emit double-bracket placeholder for: $input -> $once",
                once.contains("[REDACTED_PATH]]")
            )
            assertFalse(
                "Second pass must not emit double-bracket placeholder for: $input -> $twice",
                twice.contains("[REDACTED_PATH]]")
            )
        }

        val redactedCombined = SecretRedactor.redactText(combined)
        assertFalse(redactedCombined.contains("com.android.externalstorage"))
        assertFalse(redactedCombined.contains("Zotero"))
        assertFalse(redactedCombined.contains("AB12CD34"))
        assertFalse(redactedCombined.contains("Attention"))
        assertFalse(redactedCombined.contains("1A2B-3C4D"))
    }

    @Test
    fun crashSanitizerAndCrashReport_redactGraphUrisContentUrisAndSpacedPathsRepeatedly() {
        val graphUrl =
            "https://graph.microsoft.com/v1.0/me/drive/root:/" +
                "Zotero/storage/AB12CD34/Attention%20Is%20All%20You%20Need.pdf"
        val expectedGraph = "https://graph.microsoft.com/v1.0/me/drive/root:/[REDACTED_PATH]"

        val sanitizedGraph = CrashSanitizer.sanitize(graphUrl)
        assertEquals(expectedGraph, sanitizedGraph)
        assertEquals(sanitizedGraph, CrashSanitizer.sanitize(sanitizedGraph))

        try {
            SafeCrashRecorder.clearBreadcrumbsForTest()
            SafeCrashRecorder.leaveBreadcrumb("sync $graphUrl")

            val failure = IllegalStateException(
                "download $graphUrl: HTTP 404; " +
                    "content://com.android.externalstorage.documents/tree/primary%3AZotero: HTTP 404; " +
                    "/storage/emulated/0/Download/Attention Is All You Need.pdf: HTTP 404"
            )
            val report = SafeCrashRecorder.formatCrashReport(
                threadName = "main",
                throwable = failure
            )

            assertTrue(report.contains("root:/[REDACTED_PATH]"))
            assertFalse(report.contains("root:/[REDACTED_PATH]]"))
            assertFalse(report.contains("[REDACTED_PATH]]"))
            assertFalse(report.contains("Zotero/storage"))
            assertFalse(report.contains("primary%3AZotero"))
            assertFalse(report.contains("com.android.externalstorage"))
            assertFalse(report.contains("AB12CD34"))
            assertFalse(report.contains("Attention"))
            assertFalse(report.contains("Is All You Need"))
            assertTrue(report.contains("HTTP 404"))

            val exceptionLine = report.lineSequence()
                .first { it.contains("java.lang.IllegalStateException") }
            assertTrue(exceptionLine.contains("root:/[REDACTED_PATH]"))
            assertFalse(exceptionLine.contains("Zotero"))
            assertFalse(exceptionLine.contains("AB12CD34"))
            assertFalse(exceptionLine.contains("Attention"))
            assertTrue(exceptionLine.contains("HTTP 404"))

            val breadcrumbLine = report.lineSequence().first { it.startsWith("  - ") }
            assertTrue(breadcrumbLine.contains("root:/[REDACTED_PATH]"))
            assertFalse(breadcrumbLine.contains("Zotero"))
            assertFalse(breadcrumbLine.contains("AB12CD34"))
        } finally {
            SafeCrashRecorder.clearBreadcrumbsForTest()
        }
    }

    @Test
    fun redactText_preservesReasonTextAndSurroundingParentheses() {
        assertEquals(
            "[REDACTED_PATH]: open failed: EACCES",
            SecretRedactor.redactText(
                "/storage/emulated/0/Download/Attention Is All You Need.pdf: open failed: EACCES"
            )
        )
        assertEquals(
            "[REDACTED_PATH]: open failed: EACCES",
            SecretRedactor.redactText(
                "/mnt/media_rw/1A2B-3C4D/Download/private_notes.pdf: open failed: EACCES"
            )
        )
        assertEquals(
            "[REDACTED_PATH]: open failed: EACCES",
            SecretRedactor.redactText(
                "Zotero/storage/AB12CD34/Attention Is All You Need.pdf: open failed: EACCES"
            )
        )
        assertEquals(
            "([REDACTED_PATH])",
            SecretRedactor.redactText(
                "(content://com.android.externalstorage.documents/tree/primary%3AZotero)"
            )
        )

        val uriWithToken =
            "content://com.android.externalstorage.documents/tree/primary%3AZotero" +
                "?token=SAF_QUERY_TOKEN_123"
        val redactedWithToken = SecretRedactor.redactText(uriWithToken)
        assertFalse(redactedWithToken.contains("SAF_QUERY_TOKEN_123"))
        assertFalse(redactedWithToken.contains("Zotero"))
        assertFalse(redactedWithToken.contains("[REDACTED_PATH]]"))
        assertTrue(redactedWithToken.contains("[REDACTED_PATH]"))
    }

    @Test
    fun redactText_preservesPublicUrlsStandaloneFolderTextAndCandidateFileNames() {
        assertEquals(
            "https://example.com/paper.pdf",
            SecretRedactor.redactText("https://example.com/paper.pdf")
        )
        assertEquals(
            "Zotero/storage",
            SecretRedactor.redactText("Zotero/storage")
        )
        assertEquals(
            "Paper_v2.pdf",
            SecretRedactor.redactText("Paper_v2.pdf")
        )
    }

    @Test
    fun crashSanitizerAndRecordNonFatal_redactContentUrisAndPathTitles() {
        assertEquals(
            "denied: [REDACTED_PATH]",
            CrashSanitizer.sanitize(
                "denied: content://com.android.externalstorage.documents/tree/primary%3AZotero"
            )
        )

        SafeCrashRecorder.recordNonFatal(
            tag = "saf_take_permission",
            throwable = SecurityException(
                "Permission Denial: content://com.android.externalstorage.documents/tree/primary%3AZotero"
            )
        )
        val latest = SafeCrashRecorder.getRecentNonFatals().last()
        assertFalse(latest.contains("Zotero"))
        assertFalse(latest.contains("com.android.externalstorage"))
        assertTrue(latest.contains("java.lang.SecurityException"))
        assertTrue(latest.contains("saf_take_permission"))

        val report = SafeCrashRecorder.formatCrashReport(
            threadName = "worker",
            throwable = IllegalStateException(
                "/storage/1A2B-3C4D/Zotero/storage/AB12CD34/Attention Is All You Need.pdf" +
                    ": open failed: EACCES"
            )
        )
        assertTrue(report.contains("[REDACTED_PATH]: open failed: EACCES"))
        assertFalse(report.contains("Zotero/storage"))
        assertFalse(report.contains("AB12CD34"))
        assertFalse(report.contains("Attention"))
        assertFalse(report.contains("[REDACTED_PATH]]"))
    }

    @Test
    fun redactText_handlesFileUriPrefixFilenameParenthesesAndGraphQuery() {
        assertEquals(
            "file://[REDACTED_PATH]",
            SecretRedactor.redactText(
                "file:///storage/emulated/0/Download/My Paper (2024).pdf"
            )
        )
        assertEquals(
            "[REDACTED_PATH]",
            SecretRedactor.redactText(
                "Zotero/storage/AB12CD34/Attention Is All You Need (2024).pdf"
            )
        )
        val graphWithQuery =
            "https://graph.microsoft.com/v1.0/me/drive/root:/" +
                "Zotero/storage/KEY1/paper.pdf?\$select=id"
        val redacted = SecretRedactor.redactText(graphWithQuery)
        assertEquals(
            "https://graph.microsoft.com/v1.0/me/drive/root:/[REDACTED_PATH]",
            redacted
        )
        assertFalse(redacted.contains("select=id"))
        assertEquals(redacted, SecretRedactor.redactText(redacted))
    }

    @Test
    fun redactText_redactsKeyValueSecretsAfterAPathWithoutSwallowingTheKey() {
        val redacted = SecretRedactor.redactText(
            "failed /storage/emulated/0/a.pdf api_key: SECRET"
        )
        assertFalse("the secret after the path must not survive", redacted.contains("SECRET"))
        assertTrue(redacted.startsWith("failed [REDACTED_PATH]"))
        assertTrue(redacted.contains("[REDACTED]"))

        val relative = SecretRedactor.redactText(
            "failed Zotero/storage/KEY1/a.pdf access_token: TOKEN123"
        )
        assertFalse(relative.contains("TOKEN123"))
        assertTrue(relative.startsWith("failed [REDACTED_PATH]"))
        assertTrue(relative.contains("[REDACTED]"))

        val uriWithKey = SecretRedactor.redactText(
            "content://com.android.externalstorage.documents/tree/primary%3AZotero?access_token=SECRET123"
        )
        assertFalse(uriWithKey.contains("SECRET123"))
        assertFalse(uriWithKey.contains("[REDACTED_PATH]]"))
        assertEquals("[REDACTED_PATH]", uriWithKey)
    }

    @Test
    fun redactText_redactsOneDriveRelativePathsWithSpacedBasePathPrefix() {
        val inputs = listOf(
            "My Library/Zotero/storage/KEY1/Attention Is All You Need.pdf",
            "我的 文献/Zotero/storage/KEY1/论文 标题.pdf",
            "我的文献/Zotero storage/KEY12345/论文 Attention.pdf",
            "Zotero storage/KEY/paper.pdf"
        )
        val forbiddenFragments = listOf(
            "Library",
            "Zotero",
            "storage",
            "我的",
            "文献",
            "论文",
            "标题",
            "KEY",
            "Attention",
            "paper.pdf"
        )
        for (input in inputs) {
            val once = SecretRedactor.redactText(input)
            assertEquals(
                "Spaced OneDrive base path must be redacted as a whole: $input",
                "[REDACTED_PATH]",
                once
            )
            val twice = SecretRedactor.redactText(once)
            assertEquals("Redaction must be idempotent for: $input", once, twice)
            assertFalse(
                "First pass must not emit double-bracket placeholder for: $input -> $once",
                once.contains("[REDACTED_PATH]]")
            )
            assertFalse(
                "Second pass must not emit double-bracket placeholder for: $input -> $twice",
                twice.contains("[REDACTED_PATH]]")
            )
            for (fragment in forbiddenFragments) {
                assertFalse(
                    "Redacted output must not keep '$fragment' for: $input -> $once",
                    once.contains(fragment)
                )
            }
        }
    }

    @Test
    fun redactText_redactsSingleSpacedBasePathDirectlyBeforeStorage() {
        val wholeInputs = listOf(
            "My Library/storage/KEY1/Attention Is All You Need.pdf",
            "我的 文献/storage/KEY1/论文 标题.pdf",
            "my library/storage/KEY1/file.pdf"
        )
        val forbiddenFragments = listOf(
            "Library",
            "library",
            "My ",
            "我的",
            "文献",
            "storage",
            "KEY",
            "Attention",
            "论文",
            "标题",
            "file.pdf"
        )
        for (input in wholeInputs) {
            val once = SecretRedactor.redactText(input)
            assertEquals(
                "A single spaced base path directly before storage/ must be redacted as a whole: $input",
                "[REDACTED_PATH]",
                once
            )
            val twice = SecretRedactor.redactText(once)
            assertEquals("Redaction must be idempotent for: $input", once, twice)
            assertFalse(
                "First pass must not emit double-bracket placeholder for: $input -> $once",
                once.contains("[REDACTED_PATH]]")
            )
            for (fragment in forbiddenFragments) {
                assertFalse(
                    "Redacted output must not keep '$fragment' for: $input -> $once",
                    once.contains(fragment)
                )
            }
        }

        val punctuated = SecretRedactor.redactText(
            "My Library/storage/KEY1/file.pdf: open failed: EACCES"
        )
        assertEquals("[REDACTED_PATH]: open failed: EACCES", punctuated)
        assertEquals(punctuated, SecretRedactor.redactText(punctuated))

        val diagnostic = SecretRedactor.redactText(
            "failed to read My Library/storage/KEY1/paper.pdf"
        )
        assertEquals("failed to read [REDACTED_PATH]", diagnostic)
        assertEquals(diagnostic, SecretRedactor.redactText(diagnostic))
        assertFalse("the base path prefix must not survive", diagnostic.contains("My "))
        assertFalse("the base path prefix must not survive", diagnostic.contains("Library"))

        val diagnosticChinese = SecretRedactor.redactText(
            "failed to read 我的 文献/storage/KEY1/论文 标题.pdf"
        )
        assertEquals("failed to read [REDACTED_PATH]", diagnosticChinese)
        assertFalse("the base path prefix must not survive", diagnosticChinese.contains("我的"))
        assertFalse("the base path prefix must not survive", diagnosticChinese.contains("文献"))

        assertEquals(
            "diagnostics before a default base path keep their wording",
            "failed [REDACTED_PATH]",
            SecretRedactor.redactText("failed Zotero/storage/KEY1/paper.pdf")
        )
    }

    @Test(timeout = 5_000)
    fun redactText_scansLongWhitespaceAndSlashHeavyMessagesWithoutBacktracking() {
        val whitespaceHeavy = "Zotero ".repeat(1600) + "tail"
        assertEquals(whitespaceHeavy, SecretRedactor.redactText(whitespaceHeavy))

        val slashHeavy = "dir/".repeat(1600) + "tail"
        assertEquals(slashHeavy, SecretRedactor.redactText(slashHeavy))

        val nearMiss = "failed to read ".repeat(1600) + "storage/notakey"
        assertEquals(nearMiss, SecretRedactor.redactText(nearMiss))
    }

    @Test
    fun redactText_redactsAndroidPathsAdjacentToChineseText() {
        val inputs = listOf(
            "打开/data/user/0/io.github.lionelsy.zoteroreader/files/pdf_cache/KEY1/paper.pdf",
            "中文/sdcard/Download/private_notes.pdf",
            "中文/mnt/user/0/Zotero/storage/KEY1/paper.pdf",
            "中文/data/data/io.github.lionelsy.zoteroreader/a.pdf"
        )
        val forbiddenFragments = listOf(
            "打开",
            "中文",
            "/data/user",
            "/data/data",
            "/sdcard",
            "/mnt",
            "storage",
            "KEY1",
            "paper.pdf",
            "private_notes",
            "a.pdf",
            "io.github.lionelsy.zoteroreader"
        )
        for (input in inputs) {
            val once = SecretRedactor.redactText(input)
            assertEquals(
                "Android path next to Chinese text must be redacted as a whole: $input",
                "[REDACTED_PATH]",
                once
            )
            val twice = SecretRedactor.redactText(once)
            assertEquals("Redaction must be idempotent for: $input", once, twice)
            assertFalse(
                "First pass must not emit double-bracket placeholder for: $input -> $once",
                once.contains("[REDACTED_PATH]]")
            )
            assertFalse(
                "Second pass must not emit double-bracket placeholder for: $input -> $twice",
                twice.contains("[REDACTED_PATH]]")
            )
            for (fragment in forbiddenFragments) {
                assertFalse(
                    "Redacted output must not keep '$fragment' for: $input -> $once",
                    once.contains(fragment)
                )
            }
        }

        val punctuatedData = SecretRedactor.redactText(
            "路径：/data/data/io.github.lionelsy.zoteroreader/a.pdf"
        )
        assertEquals("路径：[REDACTED_PATH]", punctuatedData)
        assertEquals(punctuatedData, SecretRedactor.redactText(punctuatedData))

        val punctuatedUser = SecretRedactor.redactText("错误：/data/user/0/a.pdf")
        assertEquals("错误：[REDACTED_PATH]", punctuatedUser)
        assertEquals(punctuatedUser, SecretRedactor.redactText(punctuatedUser))
    }
}
