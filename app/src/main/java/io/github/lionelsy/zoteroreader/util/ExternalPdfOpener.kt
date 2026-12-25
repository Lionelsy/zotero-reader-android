package io.github.lionelsy.zoteroreader.util

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.onedrive.OneDrivePathEncoder
import io.github.lionelsy.zoteroreader.domain.ExternalPdfOpenerService
import io.github.lionelsy.zoteroreader.domain.OAuthConstants
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.io.FileNotFoundException

/**
 * Secondary read-only external PDF & URL opener invoked on demand from the embedded reader's
 * overflow ("More") menu or item detail screen.
 *
 * Security guarantees:
 * - Serves local PDFs exclusively via AndroidX [FileProvider] (`${packageName}.fileprovider`)
 *   with strictly read-only permission (`Intent.FLAG_GRANT_READ_URI_PERMISSION`, never write).
 * - Restricts [openUrl] strictly to `http://` and `https://` schemes (with bare DOI auto-resolution
 *   to `https://doi.org/...`), rejecting `file://`, `content://`, `javascript:`, or `intent:`.
 * - [openEmail] accepts only a validated `mailto:` link and never a web or local file URI.
 */
class ExternalPdfOpener() : ExternalPdfOpenerService {

    override fun openPdf(context: Context, file: File, title: String?): Result<Unit> = runCatching {
        val intent = buildReadOnlyPdfIntent(context, file, title)
        try {
            context.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            throw ActivityNotFoundException(
                context.getString(R.string.reader_external_pdf_app_missing)
            ).apply { initCause(e) }
        }
    }

    override fun openPdfWithChooser(context: Context, file: File, title: String?): Result<Unit> = runCatching {
        val baseIntent = buildReadOnlyPdfIntent(context, file, title)
        val chooserTitle = title?.trim()?.takeIf { it.isNotEmpty() }
            ?: runCatching { context.getString(R.string.choose_pdf_reader) }.getOrDefault("Open PDF with")
        val chooser = Intent.createChooser(baseIntent, chooserTitle).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        try {
            context.startActivity(chooser)
        } catch (e: ActivityNotFoundException) {
            throw ActivityNotFoundException(
                context.getString(R.string.reader_external_pdf_chooser_app_missing)
            ).apply { initCause(e) }
        }
    }

    override fun openUrl(context: Context, url: String): Result<Unit> = runCatching {
        val normalizedUrl = normalizeSafeExternalUrl(url)
            ?: throw IllegalArgumentException(context.getString(R.string.reader_external_url_unsupported))

        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(normalizedUrl)).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        try {
            context.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            throw ActivityNotFoundException(
                context.getString(R.string.reader_external_browser_missing)
            ).apply { initCause(e) }
        }
    }

    override fun openEmail(context: Context, mailtoUrl: String): Result<Unit> = runCatching {
        val plan = emailIntentPlan(mailtoUrl)
            ?: throw IllegalArgumentException(context.getString(R.string.reader_external_url_unsupported))

        // ACTION_SENDTO with a mailto: URI is the mail-only contract: a browser or a file manager
        // does not advertise it, and the system chooser lets the user pick between mail apps.
        val intent = Intent(plan.action, Uri.parse(plan.uri)).apply {
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        try {
            context.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            throw ActivityNotFoundException(
                context.getString(R.string.reader_external_email_app_missing)
            ).apply { initCause(e) }
        }
    }

    private fun buildReadOnlyPdfIntent(context: Context, file: File, title: String?): Intent {
        if (!file.exists() || !file.isFile || !file.canRead()) {
            throw FileNotFoundException(
                context.getString(R.string.reader_external_pdf_unreadable, file.name)
            )
        }

        val uri = resolveShareableUri(context, file)
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, MIME_PDF)
            // Strictly read-only URI permission; never grant write access.
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            clipData = ClipData.newUri(context.contentResolver, title ?: file.name, uri)
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
    }

    /**
     * Ensures [file] resides inside a FileProvider-covered path (`files/pdf_cache/`).
     *
     * Callers on the main thread (e.g. [io.github.lionelsy.zoteroreader.ui.MainViewModel]) SHOULD invoke this
     * on `Dispatchers.IO` beforehand so copying an external mirror PDF into
     * `files/pdf_cache/external_preview/` never blocks the UI thread.
     */
    fun prepareShareableFile(context: Context, file: File): File {
        if (!file.exists() || !file.isFile || !file.canRead()) {
            throw FileNotFoundException(
                context.getString(R.string.reader_external_pdf_unreadable_prepare, file.name)
            )
        }
        val authority = "${context.packageName}${OAuthConstants.FILE_PROVIDER_SUFFIX}"
        val alreadyCovered = runCatching {
            FileProvider.getUriForFile(context, authority, file)
        }.isSuccess
        if (alreadyCovered) return file

        // File comes from an external local mirror outside files/pdf_cache/.
        // Stage a read-only preview copy inside non-hidden files/pdf_cache/external_preview/
        // so FileProvider exposes it securely AND PdfCacheEvictor counts & LRU-evicts it.
        val cacheRoot = File((context.applicationContext ?: context).filesDir, OAuthConstants.PDF_CACHE_DIR_NAME)
        val previewDir = File(cacheRoot, EXTERNAL_PREVIEW_SUBDIR)
        if (!previewDir.exists()) {
            previewDir.mkdirs()
        }
        val safeName = OneDrivePathEncoder.sanitizeLocalFilename(
            filename = file.name,
            fallbackKey = "document",
            isPdf = true
        )
        val stagedFile = OneDrivePathEncoder.ensureWithinDirectory(
            previewDir,
            File(previewDir, safeName)
        )
        // Clean older staged previews so repeated external opens never accumulate unboundedly.
        val stagedCanonical = runCatching { stagedFile.canonicalFile }.getOrNull()
        previewDir.listFiles()?.forEach { older ->
            val same = runCatching { older.canonicalFile == stagedCanonical }.getOrDefault(false)
            if (!same) {
                runCatching { older.deleteRecursively() }
            }
        }
        file.copyTo(stagedFile, overwrite = true)
        return stagedFile
    }

    private fun resolveShareableUri(context: Context, file: File): Uri {
        val authority = "${context.packageName}${OAuthConstants.FILE_PROVIDER_SUFFIX}"
        val shareableFile = prepareShareableFile(context, file)
        return FileProvider.getUriForFile(context, authority, shareableFile)
    }

    companion object {
        private const val MIME_PDF = "application/pdf"
        internal const val EXTERNAL_PREVIEW_SUBDIR = "external_preview"
        private const val MAX_MAILTO_URL_CHARS = 2_048
        private const val MAILTO_SCHEME_PREFIX = "mailto:"
        private val MAILTO_RECIPIENT_REGEX = Regex("""^[^@\s,]+@[^@\s,]+$""")
        private val DOI_PREFIX_REGEX = Regex("""^doi:\s*(10\.\d{4,9}/\S+)$""", RegexOption.IGNORE_CASE)
        private val BARE_DOI_REGEX = Regex("""^10\.\d{4,9}/\S+$""")
        private val BARE_DOMAIN_REGEX = Regex(
            """^[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?(?:\.[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?)*\.[A-Za-z]{2,}(?:[/?#]\S*)?$"""
        )

        /**
         * Normalizes user-provided URLs, bare DOIs (`10.xxxx/...`, `doi:10.xxxx/...`), or bare
         * hostnames (`www.example.org/...`), and strictly enforces RFC-valid `http://` or `https://`
         * URLs with a non-empty host, no embedded credentials, and no control characters.
         */
        internal fun normalizeSafeExternalUrl(raw: String): String? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            if (trimmed.any { ch -> ch.code < 0x20 || ch.code == 0x7F }) return null

            val doiPrefixed = DOI_PREFIX_REGEX.matchEntire(trimmed)
            val candidate = when {
                doiPrefixed != null -> "https://doi.org/${doiPrefixed.groupValues[1]}"
                BARE_DOI_REGEX.matches(trimmed) -> "https://doi.org/$trimmed"
                trimmed.startsWith("https://", ignoreCase = true) ||
                    trimmed.startsWith("http://", ignoreCase = true) -> trimmed
                !trimmed.contains(':') && BARE_DOMAIN_REGEX.matches(trimmed) -> "https://$trimmed"
                else -> return null
            }

            if (candidate.any { it.isWhitespace() }) return null
            val parsed = candidate.toHttpUrlOrNull() ?: return null
            if (parsed.scheme != "http" && parsed.scheme != "https") return null
            if (parsed.host.isBlank()) return null
            if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return null
            return candidate
        }

        /**
         * The mail intent [openEmail] builds: `ACTION_SENDTO` with the normalized `mailto:` URI.
         * Pure, so a JVM test can prove that a crafted link never reaches another action or an
         * unnormalized URI; delivering it to a mail app still needs a device.
         */
        internal fun emailIntentPlan(mailtoUrl: String): EmailIntentPlan? {
            val normalized = normalizeSafeMailtoUrl(mailtoUrl) ?: return null
            return EmailIntentPlan(action = EMAIL_INTENT_ACTION, uri = normalized)
        }

        /** Same value as [Intent.ACTION_SENDTO], written out so the plan is testable on the JVM. */
        internal const val EMAIL_INTENT_ACTION = "android.intent.action.SENDTO"

        /**
         * Normalizes a `mailto:` link, or returns null when it is not one or its address part is
         * unusable.
         *
         * The recipient part (before an optional `?subject=…` query) must contain at least one
         * comma-separated `local@domain` address. Whitespace and control characters are rejected
         * everywhere — a raw space or newline would let a crafted link smuggle extra header lines
         * into the mail intent — and the whole link is capped at [MAX_MAILTO_URL_CHARS]. The scheme
         * is lowercased, so `MAILTO:` reaches mail apps that match the scheme literally.
         *
         * Percent-encoded bytes are judged after decoding: mail apps decode the address before
         * composing the headers, so `%0d%0a` in the recipient part is as dangerous as a raw
         * newline, and `%20` there decodes to a space the address grammar does not allow. The
         * query is checked for encoded control characters too (`%0d%0aBcc:`); an encoded space in
         * `?subject=Paper%20request` stays valid.
         */
        internal fun normalizeSafeMailtoUrl(raw: String): String? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.length > MAX_MAILTO_URL_CHARS) return null
            if (!trimmed.startsWith(MAILTO_SCHEME_PREFIX, ignoreCase = true)) return null
            val rest = trimmed.substring(MAILTO_SCHEME_PREFIX.length)
            val hasUnsafeChars = trimmed.any { ch ->
                ch.code < 0x20 || ch.code == 0x7F || ch.isWhitespace()
            }
            if (hasUnsafeChars) return null
            if (hasPercentEncodedControlChars(rest)) return null
            val recipients = rest.substringBefore('?')
            if (recipients.isEmpty()) return null
            val decodedRecipients = decodePercentBytes(recipients) ?: return null
            if (decodedRecipients.any { ch ->
                    ch.code < 0x20 || ch.code == 0x7F || ch.isWhitespace()
                }
            ) {
                return null
            }
            if (decodedRecipients.split(',').any { !MAILTO_RECIPIENT_REGEX.matches(it) }) return null
            return MAILTO_SCHEME_PREFIX + rest
        }

        /** ASCII hex digit value, or -1 for any other character. */
        private fun hexDigitValue(ch: Char): Int = when (ch) {
            in '0'..'9' -> ch - '0'
            in 'a'..'f' -> ch - 'a' + 10
            in 'A'..'F' -> ch - 'A' + 10
            else -> -1
        }

        /** Percent-decodes [value] (byte to Char), or null when a `%` is not followed by two ASCII hex digits. */
        private fun decodePercentBytes(value: String): String? {
            if (!value.contains('%')) return value
            val decoded = StringBuilder(value.length)
            var index = 0
            while (index < value.length) {
                val ch = value[index]
                if (ch == '%') {
                    if (index + 2 >= value.length) return null
                    val hi = hexDigitValue(value[index + 1])
                    val lo = hexDigitValue(value[index + 2])
                    if (hi < 0 || lo < 0) return null
                    decoded.append(((hi shl 4) or lo).toChar())
                    index += 3
                } else {
                    decoded.append(ch)
                    index++
                }
            }
            return decoded.toString()
        }

        /**
         * True when [value] carries a percent-encoded CR, LF, tab, DEL or other control byte.
         * Every `%` is examined on its own: a malformed or truncated escape advances by one
         * character only, so a control escape immediately after it is still scanned.
         */
        private fun hasPercentEncodedControlChars(value: String): Boolean {
            var index = 0
            while (index < value.length) {
                if (value[index] != '%') {
                    index++
                    continue
                }
                if (index + 2 < value.length) {
                    val hi = hexDigitValue(value[index + 1])
                    val lo = hexDigitValue(value[index + 2])
                    if (hi >= 0 && lo >= 0) {
                        val byte = (hi shl 4) or lo
                        if (byte < 0x20 || byte == 0x7F) return true
                        index += 3
                        continue
                    }
                }
                index++
            }
            return false
        }
    }
}

/**
 * The action and URI of a mail intent, after [ExternalPdfOpener.normalizeSafeMailtoUrl].
 * Separated from the `Intent` construction so the security-relevant pair is testable on the JVM.
 */
internal data class EmailIntentPlan(val action: String, val uri: String)
