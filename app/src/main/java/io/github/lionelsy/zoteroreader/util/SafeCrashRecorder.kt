package io.github.lionelsy.zoteroreader.util

import android.content.Context
import android.os.Build
import io.github.lionelsy.zoteroreader.BuildConfig
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure-Kotlin regex & explicit-secret sanitizer for local crash diagnostics.
 * Strips API keys, Bearer/Basic tokens, JWTs, OAuth/SAS query parameters, emails,
 * inline base64 payloads, and local filesystem paths while preserving exception types
 * and stack frames for debugging.
 */
object CrashSanitizer {

    const val MAX_LINE_CHARS = 300
    private const val LINE_TRUNCATION_SUFFIX = "...[truncated]"
    private const val BYTE_TRUNCATION_SUFFIX = "\n...[truncated to 16KB]"

    /**
     * Presigned download parameters not covered by [SecretRedactor]'s OAuth/SAS list:
     * AWS SigV4 (`X-Amz-*`), Google Cloud Storage V4 (`X-Goog-*`) and Azure `X-Ms-*`.
     * Applied after [SecretRedactor] so an existing `[REDACTED]` placeholder is not wrapped twice.
     */
    private val PRESIGNED_QUERY_REGEX = Regex(
        """(?i)([?&#;](?:x-amz-(?:signature|credential|security-token|session-token)|x-goog-(?:signature|credential)|x-ms-(?:signature|credential))=)(?!\[REDACTED(?:_[A-Z0-9]+)?\])([^&#\s"')<>\]]+)"""
    )

    /** Same credentials when they appear as a dumped request header instead of a query string. */
    private val PRESIGNED_HEADER_REGEX = Regex(
        """(?im)^([ \t]*(?:x-amz-(?:security-token|credential|signature)|x-goog-(?:credential|signature)|x-ms-(?:signature|credential))[ \t]*:[ \t]*)(?!\[REDACTED(?:_[A-Z0-9]+)?\]).+$"""
    )

    fun sanitize(raw: String, extraSecrets: Collection<String> = emptyList()): String {
        if (raw.isEmpty()) return ""
        var redacted = SecretRedactor.redactText(raw, extraSecrets)
        redacted = PRESIGNED_QUERY_REGEX.replace(redacted) { match ->
            "${match.groupValues[1]}$SecretRedactor.REDACTED"
        }
        redacted = PRESIGNED_HEADER_REGEX.replace(redacted) { match ->
            "${match.groupValues[1]}$SecretRedactor.REDACTED"
        }
        return redacted.lineSequence().joinToString("\n") { line ->
            if (line.length <= MAX_LINE_CHARS) {
                line
            } else {
                line.take(MAX_LINE_CHARS - LINE_TRUNCATION_SUFFIX.length) + LINE_TRUNCATION_SUFFIX
            }
        }
    }

    /**
     * Truncates [text] so its UTF-8 encoding is strictly <= [maxBytes] without splitting
     * any multi-byte UTF-8 codepoint.
     */
    fun truncateUtf8(text: String, maxBytes: Int = SafeCrashRecorder.MAX_REPORT_BYTES): String {
        require(maxBytes > 0) { "maxBytes must be positive" }
        val rawBytes = text.toByteArray(Charsets.UTF_8)
        if (rawBytes.size <= maxBytes) return text

        val suffix = if (maxBytes >= BYTE_TRUNCATION_SUFFIX.toByteArray(Charsets.UTF_8).size) {
            BYTE_TRUNCATION_SUFFIX
        } else {
            ""
        }
        val suffixBytes = suffix.toByteArray(Charsets.UTF_8).size
        val budget = (maxBytes - suffixBytes).coerceAtLeast(0)

        val sb = StringBuilder(budget)
        var usedBytes = 0
        var i = 0
        while (i < text.length) {
            val codePoint = text.codePointAt(i)
            val charCount = Character.charCount(codePoint)
            val utf8Len = utf8LengthOfCodePoint(codePoint)
            if (usedBytes + utf8Len > budget) break
            sb.appendCodePoint(codePoint)
            usedBytes += utf8Len
            i += charCount
        }
        sb.append(suffix)
        return sb.toString()
    }

    private fun utf8LengthOfCodePoint(codePoint: Int): Int = when {
        codePoint <= 0x7F -> 1
        codePoint <= 0x7FF -> 2
        codePoint <= 0xFFFF -> 3
        else -> 4
    }
}

/**
 * Minimal, dependency-free local crash recorder.
 *
 * Design guarantees:
 * - Zero Room, EncryptedSharedPreferences, or coroutine dependencies so it works safely during
 *   early startup, OOM, or Keystore failure.
 * - Redacts all potential secrets (API keys, Bearer tokens, JWTs, OAuth/SAS query parameters,
 *   emails, base64 payloads, absolute device paths) BEFORE writing to disk.
 * - Writes atomically to app-private `filesDir/last_crash.txt` capped strictly at 16 KB.
 * - Always delegates back to the previously registered [Thread.UncaughtExceptionHandler].
 */
object SafeCrashRecorder {

    const val CRASH_FILE_NAME = "last_crash.txt"
    const val MAX_REPORT_BYTES = 16 * 1024
    private const val MAX_CAUSE_DEPTH = 6
    private const val MAX_FRAMES_PER_THROWABLE = 60
    private const val MAX_BREADCRUMBS = 20
    private const val MAX_NON_FATAL_HISTORY = 5

    /**
     * Exact APK identity attached to every report. Sourced from the generated [BuildConfig]
     * constants, so it can never drift from the manifest and needs no PackageManager lookup
     * (which may fail or be slow during an OOM / early-startup crash).
     */
    data class AppBuildInfo(
        val versionName: String,
        val versionCode: Long
    ) {
        fun describe(): String = "$versionName (versionCode $versionCode)"
    }

    private val CURRENT_BUILD: AppBuildInfo = AppBuildInfo(
        versionName = BuildConfig.VERSION_NAME?.takeIf { it.isNotBlank() } ?: "unknown",
        versionCode = BuildConfig.VERSION_CODE.toLong()
    )

    private val installed = AtomicBoolean(false)
    private val handlingCrash = AtomicBoolean(false)
    private val breadcrumbLock = Any()
    private val breadcrumbs = ArrayDeque<String>(MAX_BREADCRUMBS)
    private val nonFatalLock = Any()
    private val recentNonFatals = ArrayDeque<String>(MAX_NON_FATAL_HISTORY)

    @Volatile
    private var installedCrashFile: File? = null

    /**
     * Late-bound provider for app-specific secrets (e.g. the Zotero API key) that are not
     * recognisable by the generic sanitizer patterns. Kept as a provider so it is evaluated on the
     * crashing thread and never captures a stale credential string.
     */
    @Volatile
    private var extraSecretsProvider: (() -> Collection<String>)? = null

    /**
     * Marks the thread that is already resolving secrets. The app's provider reads the encrypted
     * preferences, and that layer records a Keystore failure through [recordNonFatal] while it is
     * being constructed. Asking for the provider again from that record would re-enter it (and an
     * uninitialized `prefs` lazy) until the stack runs out, so a nested resolution contributes no
     * secrets instead. The record itself is still written.
     */
    private val resolvingExtraSecrets = ThreadLocal<Boolean>()

    internal fun setExtraSecretsProvider(provider: (() -> Collection<String>)?) {
        extraSecretsProvider = provider
    }

    private fun currentExtraSecrets(): Collection<String> {
        if (resolvingExtraSecrets.get() == true) return emptyList()
        resolvingExtraSecrets.set(true)
        return try {
            runCatching { extraSecretsProvider?.invoke() ?: emptyList() }.getOrDefault(emptyList())
        } finally {
            resolvingExtraSecrets.set(false)
        }
    }

    /**
     * Installs the global [Thread.UncaughtExceptionHandler] once. Safe to call repeatedly.
     *
     * [extraSecretsProvider] is optional and may itself throw; failures are swallowed so crash
     * handling never depends on the state of the preferences/Keystore layer.
     */
    fun install(
        context: Context,
        extraSecretsProvider: (() -> Collection<String>)? = null
    ) {
        val appContext = context.applicationContext ?: context
        val targetFile = File(appContext.filesDir, CRASH_FILE_NAME)
        installedCrashFile = targetFile
        if (extraSecretsProvider != null) {
            setExtraSecretsProvider(extraSecretsProvider)
        }
        if (!installed.compareAndSet(false, true)) return

        val previous = Thread.getDefaultUncaughtExceptionHandler()
        val handler = createHandler(
            crashFile = targetFile,
            previousHandler = previous,
            extraSecretsProvider = { currentExtraSecrets() }
        )
        Thread.setDefaultUncaughtExceptionHandler(handler)
    }

    /**
     * Records a short, non-sensitive lifecycle breadcrumb (ring buffer of up to 20 entries).
     */
    fun leaveBreadcrumb(stage: String) {
        val cleaned = stage
            .replace('\n', ' ')
            .replace('\r', ' ')
            .trim()
            .take(80)
        if (cleaned.isEmpty()) return
        val entry = "${safeUtcTimestamp()} $cleaned"
        synchronized(breadcrumbLock) {
            if (breadcrumbs.size >= MAX_BREADCRUMBS) {
                breadcrumbs.removeFirst()
            }
            breadcrumbs.addLast(entry)
        }
    }

    /**
     * Records a sanitized non-fatal exception summary in memory (never overwrites `last_crash.txt`).
     */
    fun recordNonFatal(tag: String, throwable: Throwable) {
        runCatching {
            val safeTag = tag.trim().take(48).ifEmpty { "non_fatal" }
            val safeMsg = CrashSanitizer.sanitize(throwable.message.orEmpty(), currentExtraSecrets()).take(180)
            val entry = "${safeUtcTimestamp()} [$safeTag] ${throwable.javaClass.name}: $safeMsg"
            synchronized(nonFatalLock) {
                if (recentNonFatals.size >= MAX_NON_FATAL_HISTORY) {
                    recentNonFatals.removeFirst()
                }
                recentNonFatals.addLast(entry)
            }
        }
    }

    fun getRecentNonFatals(): List<String> = synchronized(nonFatalLock) {
        recentNonFatals.toList()
    }

    fun readLastCrash(context: Context): String? {
        val appContext = context.applicationContext ?: context
        return readLastCrashForDisplay(File(appContext.filesDir, CRASH_FILE_NAME))
    }

    fun clearLastCrash(context: Context): Boolean {
        val appContext = context.applicationContext ?: context
        return clearLastCrash(File(appContext.filesDir, CRASH_FILE_NAME))
    }

    fun readLastCrash(crashFile: File): String? = runCatching {
        if (!crashFile.exists() || !crashFile.isFile) return null
        val bytes = crashFile.readBytes()
        if (bytes.isEmpty()) return null
        val bounded = if (bytes.size > MAX_REPORT_BYTES) {
            CrashSanitizer.truncateUtf8(String(bytes, Charsets.UTF_8), MAX_REPORT_BYTES)
        } else {
            String(bytes, Charsets.UTF_8)
        }
        bounded.takeIf { it.isNotBlank() }
    }.getOrNull()

    /**
     * Reads a stored crash report and strips both generic patterns and the registered explicit
     * secrets before the Settings card displays or copies it. Historical files written before a
     * credential was registered, or while the preferences were uninitialized, are covered here.
     */
    fun readLastCrashForDisplay(crashFile: File): String? =
        readLastCrash(crashFile)
            ?.let { raw -> sanitizeForDisplay(raw) }
            ?.takeIf { report -> report.isNotBlank() }

    fun clearLastCrash(crashFile: File): Boolean = runCatching {
        val tempFile = File(crashFile.parentFile, "${crashFile.name}.tmp")
        if (tempFile.exists()) {
            tempFile.delete()
        }
        if (!crashFile.exists()) true else crashFile.delete()
    }.getOrDefault(false)

    fun sanitize(raw: String, extraSecrets: Collection<String> = emptyList()): String =
        CrashSanitizer.sanitize(raw, extraSecrets)

    /**
     * Sanitizes diagnostics for display/export with both the generic patterns and the app's
     * registered explicit secret provider, so bare credentials recorded during provider re-entry
     * or before preferences were ready are removed as well.
     */
    fun sanitizeForDisplay(raw: String): String =
        CrashSanitizer.sanitize(raw, currentExtraSecrets())

    /**
     * Resolves the registered provider once and returns a snapshot list. The thread-local reentry
     * guard and provider-exception fallback (empty collection) are unchanged. The production
     * provider reads the encrypted preferences, so call this off the main thread.
     */
    fun extraSecretsForDisplay(): List<String> = currentExtraSecrets().toList()

    /**
     * Pure sanitizer with an explicit secrets snapshot; never resolves the provider. May process
     * large text, so the settings screen calls it off the main thread.
     */
    fun sanitizeForDisplay(raw: String, secrets: Collection<String>): String =
        CrashSanitizer.sanitize(raw, secrets)

    /** Batch helper: sanitizes every raw entry with the same secrets snapshot, order preserved. */
    fun sanitizeForDisplayBatch(rawEntries: List<String>, secrets: Collection<String>): List<String> =
        rawEntries.map { raw -> sanitizeForDisplay(raw, secrets) }

    /**
     * Raw `last_crash.txt` text (16 KiB bounded, blank -> null) WITHOUT secrets resolution or
     * sanitizing. File I/O: call off the main thread. The caller must sanitize it before display
     * or export.
     */
    fun readLastCrashRaw(context: Context): String? {
        val appContext = context.applicationContext ?: context
        return readLastCrash(File(appContext.filesDir, CRASH_FILE_NAME))
    }

    fun formatCrashReport(
        threadName: String,
        throwable: Throwable,
        extraSecrets: Collection<String> = emptyList(),
        maxBytes: Int = MAX_REPORT_BYTES,
        appBuild: AppBuildInfo = CURRENT_BUILD
    ): String {
        val sb = StringBuilder(2048)
        val charBudget = (maxBytes * 2).coerceAtLeast(1024)

        sb.append("ZoteroOD Crash Report (Sanitized)\n")
        sb.append(
            "Notice: API keys, OAuth tokens, presigned URL parameters, emails, and paths " +
                "are automatically redacted.\n"
        )
        sb.append("Timestamp: ").append(safeUtcTimestamp()).append('\n')
        sb.append("App: ")
            .append(CrashSanitizer.sanitize(appBuild.describe(), extraSecrets))
            .append('\n')
        sb.append("Thread: ").append(CrashSanitizer.sanitize(threadName, extraSecrets).take(80)).append('\n')
        sb.append("Device: ")
            .append(CrashSanitizer.sanitize(safeDeviceSummary(), extraSecrets))
            .append('\n')
        sb.append("Heap: ").append(safeHeapSummary()).append('\n')

        val crumbs = snapshotBreadcrumbs()
        if (crumbs.isNotEmpty()) {
            sb.append("Breadcrumbs:\n")
            for (crumb in crumbs) {
                if (sb.length >= charBudget) break
                sb.append("  - ").append(CrashSanitizer.sanitize(crumb, extraSecrets)).append('\n')
            }
        }

        sb.append("StackTrace:\n")
        val visited = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        var current: Throwable? = throwable
        var depth = 0
        while (current != null && depth < MAX_CAUSE_DEPTH && visited.add(current)) {
            if (sb.length >= charBudget) break
            if (depth > 0) {
                sb.append("Caused by: ")
            }
            sb.append(current.javaClass.name)
            val safeMessage = CrashSanitizer.sanitize(current.message.orEmpty(), extraSecrets)
            if (safeMessage.isNotEmpty()) {
                sb.append(": ").append(safeMessage)
            }
            sb.append('\n')

            val frames = runCatching { current.stackTrace }.getOrNull().orEmpty()
            val frameLimit = minOf(frames.size, MAX_FRAMES_PER_THROWABLE)
            for (index in 0 until frameLimit) {
                if (sb.length >= charBudget) break
                sb.append("    at ")
                    .append(CrashSanitizer.sanitize(frames[index].toString(), extraSecrets))
                    .append('\n')
            }
            if (frames.size > frameLimit && sb.length < charBudget) {
                sb.append("    ... ").append(frames.size - frameLimit).append(" more\n")
            }

            current = current.cause
            depth++
        }

        val sanitizedFull = CrashSanitizer.sanitize(sb.toString(), extraSecrets)
        return CrashSanitizer.truncateUtf8(sanitizedFull, maxBytes)
    }

    fun recordCrashToFile(
        crashFile: File,
        threadName: String,
        throwable: Throwable,
        extraSecrets: Collection<String> = emptyList()
    ) {
        val report = formatCrashReport(
            threadName = threadName,
            throwable = throwable,
            extraSecrets = extraSecrets,
            maxBytes = MAX_REPORT_BYTES
        )
        writeAtomically(crashFile, report.toByteArray(Charsets.UTF_8))
    }

    internal fun createHandler(
        crashFile: File,
        previousHandler: Thread.UncaughtExceptionHandler?,
        reentrancyGuard: AtomicBoolean = handlingCrash,
        extraSecretsProvider: () -> Collection<String> = { emptyList() }
    ): Thread.UncaughtExceptionHandler {
        return Thread.UncaughtExceptionHandler { thread, throwable ->
            val acquired = reentrancyGuard.compareAndSet(false, true)
            try {
                if (acquired) {
                    runCatching {
                        val secrets = runCatching { extraSecretsProvider() }.getOrDefault(emptyList())
                        recordCrashToFile(
                            crashFile = crashFile,
                            threadName = thread.name,
                            throwable = throwable,
                            extraSecrets = secrets
                        )
                    }
                }
            } finally {
                if (acquired) {
                    reentrancyGuard.set(false)
                }
                previousHandler?.uncaughtException(thread, throwable)
            }
        }
    }

    internal fun clearBreadcrumbsForTest() {
        synchronized(breadcrumbLock) {
            breadcrumbs.clear()
        }
    }

    internal fun clearRecentNonFatalsForTest() {
        synchronized(nonFatalLock) {
            recentNonFatals.clear()
        }
    }

    private fun snapshotBreadcrumbs(): List<String> = synchronized(breadcrumbLock) {
        breadcrumbs.toList()
    }

    private fun writeAtomically(targetFile: File, payload: ByteArray) {
        val parent = targetFile.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val tempFile = File(parent, "${targetFile.name}.tmp")
        val wroteTemp = runCatching {
            FileOutputStream(tempFile).use { fos ->
                fos.write(payload)
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            if (targetFile.exists() && !tempFile.renameTo(targetFile)) {
                targetFile.delete()
                tempFile.renameTo(targetFile)
            } else if (!targetFile.exists()) {
                tempFile.renameTo(targetFile)
            } else {
                true
            }
        }.getOrDefault(false)

        if (!wroteTemp) {
            runCatching { if (tempFile.exists()) tempFile.delete() }
            FileOutputStream(targetFile).use { fos ->
                fos.write(payload)
                fos.flush()
            }
        }
    }

    private fun safeUtcTimestamp(): String = runCatching {
        Instant.now().toString()
    }.getOrDefault("unknown-time")

    /**
     * Device fingerprint for triage: Android release + SDK level (the field support needs), the
     * manufacturer/model and the primary ABI. No serial, advertising id, locale or account data.
     */
    private fun safeDeviceSummary(): String = runCatching {
        val sdk = Build.VERSION.SDK_INT
        val release = Build.VERSION.RELEASE.orEmpty().trim()
        val os = if (release.isEmpty()) "Android (SDK $sdk)" else "Android $release (SDK $sdk)"
        val manufacturer = Build.MANUFACTURER?.trim().orEmpty()
        val model = Build.MODEL?.trim().orEmpty()
        val hw = listOf(manufacturer, model)
            .filter { it.isNotEmpty() }
            .joinToString(" ")
            .ifEmpty { "jvm" }
        val abi = Build.SUPPORTED_ABIS?.firstOrNull().orEmpty()
        listOf(os, hw, abi).filter { it.isNotEmpty() }.joinToString(", ")
    }.getOrDefault("JVM")

    private fun safeHeapSummary(): String = runCatching {
        val rt = Runtime.getRuntime()
        val usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)
        val maxMb = rt.maxMemory() / (1024L * 1024L)
        "${usedMb}MB / ${maxMb}MB"
    }.getOrDefault("unknown")
}
