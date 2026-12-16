package io.github.lionelsy.zoteroreader.util

import io.github.lionelsy.zoteroreader.data.onedrive.OneDriveAuthException
import io.github.lionelsy.zoteroreader.data.onedrive.SafeDownloadException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class SafeCrashRecorderTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @After
    fun tearDown() {
        SafeCrashRecorder.clearBreadcrumbsForTest()
    }

    @Test
    fun sanitize_redactsApiKeysBearerTokensJwtsQueryParamsEmailsPathsAndBase64() {
        val raw = """
            Header Zotero-API-Key: ZOTERO_SUPER_SECRET_9999
            Authorization: Bearer live_access_token_xyz123
            JWT eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c
            URL https://public.bn.files.1drv.com/dl?code=AUTH_CODE_777&state=CSRF_STATE_888&token=TOK_111&sig=SIG_222&tempauth=SAS_333&api_key=K_444&ok=keep_me
            JSON {"access_token":"JSON_ACC_555","refresh_token":"JSON_REF_666","code_verifier":"VERIFIER_777"}
            TruncatedJSON {"access_token":"TRUNCATED_TOK_888
            Email researcher.ada@university.edu
            Img data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==
            Path1 /data/user/0/io.github.lionelsy.zoteroreader/files/pdf_cache/KEY1/paper.pdf
            Path2 /storage/emulated/0/Download/private_notes.pdf
            Explicit CUSTOM_RAW_KEY_42
        """.trimIndent()

        val sanitized = SafeCrashRecorder.sanitize(raw, extraSecrets = listOf("CUSTOM_RAW_KEY_42"))

        val forbiddenSecrets = listOf(
            "ZOTERO_SUPER_SECRET_9999",
            "live_access_token_xyz123",
            "SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c",
            "AUTH_CODE_777",
            "CSRF_STATE_888",
            "TOK_111",
            "SIG_222",
            "SAS_333",
            "K_444",
            "JSON_ACC_555",
            "JSON_REF_666",
            "VERIFIER_777",
            "TRUNCATED_TOK_888",
            "researcher.ada@university.edu",
            "iVBORw0KGgoAAAANSUhEUg",
            "/data/user/0/io.github.lionelsy.zoteroreader",
            "/storage/emulated/0/Download",
            "CUSTOM_RAW_KEY_42"
        )
        for (secret in forbiddenSecrets) {
            assertFalse("Sanitized output must not contain secret: $secret\nOutput:\n$sanitized", sanitized.contains(secret))
        }

        assertTrue("Non-sensitive query parameter should be preserved", sanitized.contains("ok=keep_me"))
        assertFalse("Redacted placeholder must not get double-bracketed", sanitized.contains("[REDACTED]]"))
    }

    @Test
    fun formatCrashReport_preservesExceptionChainAndAppFrames_whileRedactingSecrets() {
        val rootCause = IllegalArgumentException(
            "Callback failed: zoterood://oauth/callback?code=SECRET_CODE_123&sig=SECRET_SIG_456&token=SECRET_TOK_789"
        )
        val topException = IllegalStateException(
            "Request failed with Authorization: Bearer SECRET_BEARER_999",
            rootCause
        )

        val report = SafeCrashRecorder.formatCrashReport(
            threadName = "main",
            throwable = topException
        )

        assertTrue(report.contains("java.lang.IllegalStateException"))
        assertTrue(report.contains("Caused by: java.lang.IllegalArgumentException"))
        assertTrue(report.contains("io.github.lionelsy.zoteroreader.util.SafeCrashRecorderTest"))
        assertFalse(report.contains("SECRET_CODE_123"))
        assertFalse(report.contains("SECRET_SIG_456"))
        assertFalse(report.contains("SECRET_TOK_789"))
        assertFalse(report.contains("SECRET_BEARER_999"))
    }

    @Test
    fun recordReadAndClearLastCrash_enforces16KbUtf8CapAndClearsCleanly() {
        val crashFile = File(tempFolder.root, SafeCrashRecorder.CRASH_FILE_NAME)

        // Build a large synthetic exception with multi-byte UTF-8 characters and many stack frames.
        val syntheticFrames = Array(200) { idx ->
            StackTraceElement(
                "io.github.lionelsy.zoteroreader.synthetic.VeryLongDiagnosticClassNameForTestingUtf8Truncation中文$idx",
                "renderLargeLibraryItemRowNumber$idx",
                "SyntheticSourceFile$idx.kt",
                idx + 1
            )
        }
        val hugeException = RuntimeException("启动异常中文描述_" + "甲乙丙丁".repeat(400)).apply {
            stackTrace = syntheticFrames
        }

        SafeCrashRecorder.recordCrashToFile(
            crashFile = crashFile,
            threadName = "main",
            throwable = hugeException
        )

        assertTrue("Crash file must be created", crashFile.exists())
        val rawBytes = crashFile.readBytes()
        assertTrue(
            "Crash file must be strictly <= 16KB, got ${rawBytes.size} bytes",
            rawBytes.size <= SafeCrashRecorder.MAX_REPORT_BYTES
        )

        val readBack = SafeCrashRecorder.readLastCrash(crashFile)
        assertNotNull(readBack)
        assertFalse("UTF-8 truncation must not emit replacement char", readBack!!.contains('\uFFFD'))
        assertTrue(readBack.toByteArray(Charsets.UTF_8).size <= SafeCrashRecorder.MAX_REPORT_BYTES)

        assertTrue(SafeCrashRecorder.clearLastCrash(crashFile))
        assertFalse(crashFile.exists())
        assertNull(SafeCrashRecorder.readLastCrash(crashFile))
    }

    @Test
    fun uncaughtExceptionHandler_writesSanitizedCrashAndDelegatesToPreviousHandler() {
        val crashFile = File(tempFolder.root, SafeCrashRecorder.CRASH_FILE_NAME)
        val delegatedCount = AtomicInteger(0)
        val previous = Thread.UncaughtExceptionHandler { _, _ -> delegatedCount.incrementAndGet() }

        val handler = SafeCrashRecorder.createHandler(
            crashFile = crashFile,
            previousHandler = previous,
            reentrancyGuard = AtomicBoolean(false),
            extraSecretsProvider = { listOf("MY_ZOTERO_SECRET_8888") }
        )

        val crash = IllegalStateException(
            "Crash with MY_ZOTERO_SECRET_8888 and https://dl.example/file?tempauth=SENSITIVE_SAS_99"
        )
        handler.uncaughtException(Thread.currentThread(), crash)

        assertEquals(1, delegatedCount.get())
        val stored = SafeCrashRecorder.readLastCrash(crashFile)
        assertNotNull(stored)
        assertTrue(stored!!.contains("java.lang.IllegalStateException"))
        assertFalse(stored.contains("MY_ZOTERO_SECRET_8888"))
        assertFalse(stored.contains("SENSITIVE_SAS_99"))
    }

    @Test
    fun uncaughtExceptionHandler_reentrancyGuardPreventsRecursiveOverwrite() {
        val crashFile = File(tempFolder.root, SafeCrashRecorder.CRASH_FILE_NAME)
        crashFile.writeText("ORIGINAL_CRASH_REPORT")
        val delegatedCount = AtomicInteger(0)
        val previous = Thread.UncaughtExceptionHandler { _, _ -> delegatedCount.incrementAndGet() }

        val handler = SafeCrashRecorder.createHandler(
            crashFile = crashFile,
            previousHandler = previous,
            reentrancyGuard = AtomicBoolean(true)
        )

        handler.uncaughtException(Thread.currentThread(), RuntimeException("secondary crash"))

        assertEquals(1, delegatedCount.get())
        assertEquals("ORIGINAL_CRASH_REPORT", SafeCrashRecorder.readLastCrash(crashFile))
    }

    @Test
    fun recordNonFatal_redactsExtraSecretsAndKeepsExceptionContext() {
        val fakeApiKey = "NON_FATAL_ZOTERO_KEY_2468"
        val fakeRefreshToken = "NON_FATAL_ONEDRIVE_REFRESH_1357"
        try {
            SafeCrashRecorder.setExtraSecretsProvider { listOf(fakeApiKey, fakeRefreshToken) }

            SafeCrashRecorder.recordNonFatal(
                tag = "sync",
                throwable = IllegalStateException(
                    "push failed with $fakeApiKey and $fakeRefreshToken while copying an attachment"
                )
            )

            val latest = SafeCrashRecorder.getRecentNonFatals().last()
            assertFalse(
                "Non-fatal entry must not contain the API key\nEntry:\n$latest",
                latest.contains(fakeApiKey)
            )
            assertFalse(
                "Non-fatal entry must not contain the OneDrive refresh token\nEntry:\n$latest",
                latest.contains(fakeRefreshToken)
            )
            assertTrue(latest.contains("java.lang.IllegalStateException"))
            assertTrue(latest.contains("while copying an attachment"))
        } finally {
            SafeCrashRecorder.setExtraSecretsProvider(null)
        }
    }

    @Test
    fun recordNonFatal_doesNotReenterItsOwnSecretProvider() {
        val providerCalls = AtomicInteger(0)
        val fakeKey = "NESTED_ZOTERO_KEY_8642"
        try {
            // Mirrors AppPreferences: while being constructed it records a non-fatal Keystore
            // failure, and the provider that is reading it is asked for secrets again.
            SafeCrashRecorder.setExtraSecretsProvider {
                providerCalls.incrementAndGet()
                SafeCrashRecorder.recordNonFatal(
                    tag = "keystore_init_first",
                    throwable = IllegalStateException("encrypted store failed with $fakeKey")
                )
                listOf(fakeKey)
            }

            SafeCrashRecorder.recordNonFatal(
                tag = "outer",
                throwable = IllegalStateException("outer failure with $fakeKey")
            )

            assertEquals("the provider must be asked once, not recursively", 1, providerCalls.get())
            val entries = SafeCrashRecorder.getRecentNonFatals()
            val nested = entries.last { it.contains("[keystore_init_first]") }
            val outer = entries.last { it.contains("[outer]") }
            assertTrue("the nested record must still be written", nested.contains("java.lang.IllegalStateException"))
            assertFalse("the outer record must still be redacted", outer.contains(fakeKey))
            assertTrue(outer.contains("java.lang.IllegalStateException"))
            // Display/export runs the sanitizer again once the credentials are readable, so the
            // bare value recorded during the re-entrant call never reaches the screen.
            SafeCrashRecorder.setExtraSecretsProvider { listOf(fakeKey) }
            val displayedNested = SafeCrashRecorder.sanitizeForDisplay(nested)
            assertFalse(
                "the nested record must be redacted for display once credentials are readable",
                displayedNested.contains(fakeKey)
            )
            assertTrue(displayedNested.contains("[REDACTED]"))
        } finally {
            SafeCrashRecorder.setExtraSecretsProvider(null)
        }
    }

    @Test
    fun recordNonFatal_stillRecordsWhenSecretProviderThrows() {
        try {
            SafeCrashRecorder.setExtraSecretsProvider { throw IllegalStateException("keystore unavailable") }

            SafeCrashRecorder.recordNonFatal(
                tag = "sync",
                throwable = IllegalArgumentException("sync failed while reading preferences")
            )

            val latest = SafeCrashRecorder.getRecentNonFatals().last()
            assertTrue(latest.contains("java.lang.IllegalArgumentException"))
            assertTrue(latest.contains("sync failed while reading preferences"))
        } finally {
            SafeCrashRecorder.setExtraSecretsProvider(null)
        }
    }

    @Test
    fun readLastCrashForDisplay_redactsRegisteredBareCredentialsAndGenericSecrets() {
        val bareKey = "LEGACY_BARE_ZOTERO_KEY_97531"
        val bareAccess = "LEGACY_BARE_ACCESS_TOKEN_86420"
        val email = "legacy.owner@example.org"
        val crashFile = File(tempFolder.root, "legacy_last_crash.txt")
        crashFile.writeText(
            listOf(
                "ZoteroOD Crash Report (Sanitized)",
                "java.lang.IllegalStateException: failed with $bareKey and $bareAccess for $email",
                "at io.example.Legacy.run(Legacy.kt:1)"
            ).joinToString("\n")
        )
        try {
            SafeCrashRecorder.setExtraSecretsProvider { listOf(bareKey, bareAccess) }

            val display = SafeCrashRecorder.readLastCrashForDisplay(crashFile)

            assertNotNull(display)
            assertFalse(display!!.contains(bareKey))
            assertFalse(display.contains(bareAccess))
            assertFalse(display.contains(email))
            assertTrue(display.contains("[REDACTED]"))
            assertTrue(display.contains("java.lang.IllegalStateException"))
            assertTrue(display.contains("io.example.Legacy.run"))
            assertNull(
                SafeCrashRecorder.readLastCrashForDisplay(
                    File(tempFolder.root, "missing_last_crash.txt")
                )
            )
        } finally {
            SafeCrashRecorder.setExtraSecretsProvider(null)
        }
    }

    @Test
    fun leaveBreadcrumb_keepsBoundedRingBufferOf20Entries() {
        SafeCrashRecorder.clearBreadcrumbsForTest()
        for (i in 0 until 25) {
            SafeCrashRecorder.leaveBreadcrumb("stage-$i")
        }

        val report = SafeCrashRecorder.formatCrashReport("main", RuntimeException("boom"))
        assertFalse(report.contains("stage-0\n"))
        assertFalse(report.contains("stage-4\n"))
        assertTrue(report.contains("stage-5"))
        assertTrue(report.contains("stage-24"))
    }

    @Test
    fun recordNonFatal_keepsOnlyNewestFiveInOldToNewOrderWithRedactedMessages() {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val tags = listOf(
            "keystore_init_retry",
            "warmup_prefs",
            "keystore_init_retry",
            "warmup_prefs",
            "keystore_init_retry",
            "warmup_prefs"
        )

        tags.forEachIndexed { index, tag ->
            val step = index + 1
            val token = "RING_TOKEN_$step"
            val email = "ring.user$step@example.test"
            val path = "/storage/emulated/0/Zotero/ring_private_$step.pdf"
            val failure = if (step % 2 == 0) {
                IllegalStateException(
                    "warmup step $step with Authorization: Bearer $token for $email at $path"
                )
            } else {
                RuntimeException(
                    "keystore step $step with Authorization: Bearer $token for $email at $path"
                )
            }
            SafeCrashRecorder.recordNonFatal(tag, failure)
        }

        val entries = SafeCrashRecorder.getRecentNonFatals()

        assertEquals("the ring buffer keeps only the newest five entries", 5, entries.size)
        assertEquals(
            listOf("2", "3", "4", "5", "6"),
            entries.map { entry ->
                Regex("""\bstep (\d+)\b""").find(entry)?.groupValues?.get(1)
                    ?: error("missing step marker in entry: $entry")
            }
        )
        assertEquals(
            listOf(
                "warmup_prefs",
                "keystore_init_retry",
                "warmup_prefs",
                "keystore_init_retry",
                "warmup_prefs"
            ),
            entries.map { entry ->
                listOf("keystore_init_retry", "warmup_prefs").firstOrNull { tag ->
                    entry.contains("[$tag]")
                } ?: error("missing tag in entry: $entry")
            }
        )
        entries.forEachIndexed { index, entry ->
            val step = index + 2
            val expectedType = if (step % 2 == 0) {
                "java.lang.IllegalStateException"
            } else {
                "java.lang.RuntimeException"
            }
            assertTrue("entry must keep its exception type: $entry", entry.contains(expectedType))
            assertTrue("entry must keep its redacted message: $entry", entry.contains("step $step"))
            assertTrue("entry must keep a redaction marker: $entry", entry.contains("[REDACTED]"))
            assertTrue("entry must redact the path: $entry", entry.contains("[REDACTED_PATH]"))
            assertFalse(
                "entry must not contain the bearer token: $entry",
                entry.contains("RING_TOKEN_$step")
            )
            assertFalse(
                "entry must not contain the email: $entry",
                entry.contains("ring.user$step@example.test")
            )
            assertFalse(
                "entry must not contain the device path: $entry",
                entry.contains("/storage/emulated/0")
            )
        }
    }

    @Test
    fun secretRedactor_userFacingAllowsOnlySafeExceptions() {
        assertEquals(
            "安全提示",
            SecretRedactor.userFacing(OneDriveAuthException("安全提示"), "fallback")
        )
        assertEquals(
            "下载失败",
            SecretRedactor.userFacing(SafeDownloadException("下载失败"), "fallback")
        )
        assertEquals(
            "fallback",
            SecretRedactor.userFacing(RuntimeException("Authorization: Bearer TOP_SECRET_999"), "fallback")
        )
        assertEquals(
            "fallback",
            SecretRedactor.userFacing(null, "fallback")
        )
        assertEquals(
            "a [REDACTED] b",
            SecretRedactor.strip("a SECRET123 b", "SECRET123", null, "ab")
        )
    }
}
