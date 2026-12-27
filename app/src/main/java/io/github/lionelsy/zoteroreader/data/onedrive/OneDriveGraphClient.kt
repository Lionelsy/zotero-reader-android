package io.github.lionelsy.zoteroreader.data.onedrive

import android.util.Log
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.domain.AppStrings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.ConnectionSpec
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.text.Normalizer
import java.util.Locale

class DownloadCancelledException(
    attachmentKey: String
) : CancellationException("Download cancelled for attachment $attachmentKey")

internal class GraphUnauthorizedException : IOException("OneDrive Graph API returned HTTP 401 Unauthorized")

internal class PreSignedUrlExpiredException(
    val httpCode: Int
) : IOException("OneDrive pre-signed download URL rejected (HTTP $httpCode)")

/**
 * Non-success HTTP status on a file download (`@microsoft.graph.downloadUrl` or `/content`).
 * The message only carries the status code - never the request URL or any SAS query parameter -
 * so it is safe to keep as a distinct type for retry classification. 401/403 on a pre-signed URL
 * and 401 on `/content` keep their dedicated exceptions ([PreSignedUrlExpiredException],
 * [GraphUnauthorizedException]) because they drive the token-refresh fallback chain.
 */
internal class GraphDownloadHttpException(
    val httpCode: Int,
    val retryAfterSeconds: Long?
) : IOException("OneDrive file download failed (HTTP $httpCode)")

/**
 * Network-layer interceptor that prevents `Authorization: Bearer` headers from ever leaking to
 * foreign origins on HTTP redirects (e.g. `/content` -> 302 -> Azure Blob/CDN) and blocks any
 * HTTPS -> HTTP cleartext redirect downgrade in production.
 */
internal class BearerHostGuardInterceptor(
    private val allowedGraphHost: String?,
    private val allowedGraphPort: Int,
    private val requireHttps: Boolean
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (requireHttps && !request.url.isHttps) {
            throw IOException("Blocked cleartext redirect on OneDrive Graph client")
        }
        val sameOrigin = allowedGraphHost != null &&
            request.url.host.equals(allowedGraphHost, ignoreCase = true) &&
            request.url.port == allowedGraphPort
        val outbound = if (!sameOrigin && request.header("Authorization") != null) {
            request.newBuilder()
                .removeHeader("Authorization")
                .build()
        } else {
            request
        }
        return chain.proceed(outbound)
    }
}

/**
 * Read-only guard for everything that leaves through a OneDrive client, the counterpart of the
 * Zotero client's `ZoteroReadOnlyHeaderInterceptor`: only HTTP GET may proceed, and every other
 * method is refused before it reaches the network.
 *
 * The app asks for `Files.Read User.Read offline_access` and has no call site that needs another
 * method, so the check does not depend on the destination host. That covers `graph.microsoft.com`
 * (metadata lookups, `/content`) as well as the pre-signed `@microsoft.graph.downloadUrl` and the
 * redirect targets of `/content`, which are GETs too and are therefore not affected.
 *
 * The failure carries the method only. The request URL is deliberately left out: a pre-signed
 * download URL holds its credential in the query string.
 */
internal class GraphReadOnlyInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (!request.method.equals("GET", ignoreCase = true)) {
            throw IOException(
                "OneDrive Graph client is strictly read-only; blocked non-GET request: ${request.method}"
            )
        }
        return chain.proceed(request)
    }
}

internal enum class OneDrivePathError {
    INVALID_PATH_CHARACTERS,
    EMPTY_BASE_PATH,
    PATH_TRAVERSAL_SEGMENT,
    INVALID_ATTACHMENT_KEY,
    EMPTY_FILENAME,
    INVALID_FILENAME_SEGMENT,
    INVALID_ITEM_ID;

    /** True when the stored OneDrive base path in Settings is what the user must fix. */
    val isOneDriveBasePathProblem: Boolean
        get() = this == INVALID_PATH_CHARACTERS ||
            this == EMPTY_BASE_PATH ||
            this == PATH_TRAVERSAL_SEGMENT
}

/**
 * Path validation failure raised by [OneDrivePathEncoder] and item-id checks. It stays an
 * [IllegalArgumentException] so existing callers keep their contract, and carries a [reason]
 * that becomes a localized message only when the failure is shown to the user.
 */
internal class InvalidOneDrivePathException(
    val reason: OneDrivePathError
) : IllegalArgumentException(reason.name) {
    fun userMessage(strings: AppStrings): String = when (reason) {
        OneDrivePathError.INVALID_PATH_CHARACTERS ->
            strings[R.string.data_onedrive_graph_invalid_path_characters]
        OneDrivePathError.EMPTY_BASE_PATH ->
            strings[R.string.data_onedrive_graph_empty_base_path]
        OneDrivePathError.PATH_TRAVERSAL_SEGMENT ->
            strings[R.string.data_onedrive_graph_path_traversal_segment]
        OneDrivePathError.INVALID_ATTACHMENT_KEY ->
            strings[R.string.data_onedrive_graph_invalid_attachment_key]
        OneDrivePathError.EMPTY_FILENAME ->
            strings[R.string.data_onedrive_graph_empty_filename]
        OneDrivePathError.INVALID_FILENAME_SEGMENT ->
            strings[R.string.data_onedrive_graph_invalid_filename]
        OneDrivePathError.INVALID_ITEM_ID ->
            strings[R.string.data_onedrive_graph_invalid_item_id]
    }
}

/**
 * RFC 3986 path-segment encoder and anti-path-traversal validator for Microsoft Graph OneDrive
 * path-based addressing (`root:/{segment1}/{segment2}`) and local cache file safety.
 */
object OneDrivePathEncoder {

    private val SAFE_KEY_REGEX = Regex("^[A-Za-z0-9_-]{1,64}$")
    private val UNSAFE_LOCAL_FILENAME_CHARS = Regex("""[\\/:*?"<>|\u0000-\u001F\u007F]""")
    private val HEX_DIGITS = charArrayOf(
        '0', '1', '2', '3', '4', '5', '6', '7',
        '8', '9', 'A', 'B', 'C', 'D', 'E', 'F'
    )
    private const val MAX_LOCAL_FILENAME_BYTES = 180

    /**
     * Percent-encodes a single URI path segment per RFC 3986 §2.3:
     * unreserved characters (`ALPHA / DIGIT / "-" / "." / "_" / "~"`) pass through verbatim;
     * all other UTF-8 bytes (including spaces -> `%20`, colons -> `%3A`, CJK characters, `#`, `?`, `%`)
     * are encoded as uppercase `%XX`.
     */
    fun encodeSegment(segment: String): String {
        val bytes = segment.toByteArray(Charsets.UTF_8)
        val out = StringBuilder(bytes.size * 2)
        for (rawByte in bytes) {
            val b = rawByte.toInt() and 0xFF
            if (isUnreservedRfc3986(b)) {
                out.append(b.toChar())
            } else {
                out.append('%')
                out.append(HEX_DIGITS[b ushr 4])
                out.append(HEX_DIGITS[b and 0x0F])
            }
        }
        return out.toString()
    }

    /**
     * Validates and RFC-3986-encodes a slash-separated relative OneDrive path while preserving `/`.
     * Rejects path traversal segments (`.`, `..`), backslashes, and null bytes.
     */
    fun encodeRelativePath(relativePath: String): String {
        if (relativePath.contains('\u0000') || relativePath.contains('\\')) {
            throw InvalidOneDrivePathException(OneDrivePathError.INVALID_PATH_CHARACTERS)
        }
        val segments = relativePath.trim().trim('/').split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) {
            throw InvalidOneDrivePathException(OneDrivePathError.EMPTY_BASE_PATH)
        }
        return segments.joinToString("/") { seg ->
            if (seg == "." || seg == "..") {
                throw InvalidOneDrivePathException(OneDrivePathError.PATH_TRAVERSAL_SEGMENT)
            }
            encodeSegment(seg)
        }
    }

    /**
     * Strictly validates a Zotero attachment key used as a path segment both remotely and locally.
     */
    fun validateAttachmentKey(attachmentKey: String): String {
        val trimmed = attachmentKey.trim()
        if (trimmed.isEmpty() || !SAFE_KEY_REGEX.matches(trimmed)) {
            throw InvalidOneDrivePathException(OneDrivePathError.INVALID_ATTACHMENT_KEY)
        }
        return trimmed
    }

    /**
     * Validates a remote filename segment (must not contain path separators or traversal markers).
     * Colons, spaces, and non-ASCII characters are permitted and will be RFC-3986 encoded.
     */
    fun validateRemoteFilename(filename: String): String {
        val trimmed = filename.trim()
        if (trimmed.isEmpty()) {
            throw InvalidOneDrivePathException(OneDrivePathError.EMPTY_FILENAME)
        }
        if (trimmed == "." ||
            trimmed == ".." ||
            trimmed.contains('/') ||
            trimmed.contains('\\') ||
            trimmed.contains('\u0000')
        ) {
            throw InvalidOneDrivePathException(OneDrivePathError.INVALID_FILENAME_SEGMENT)
        }
        return trimmed
    }

    private fun utf8LengthOfCodePoint(codePoint: Int): Int = when {
        codePoint <= 0x7F -> 1
        codePoint <= 0x7FF -> 2
        codePoint <= 0xFFFF -> 3
        else -> 4
    }

    /**
     * UTF-8 byte length measured per Unicode code point. A lone surrogate (which UTF-8 cannot
     * encode) counts as three bytes, the length of the replacement character it would become, so
     * budgets stay conservative before [replaceUnpairedSurrogates] runs.
     */
    private fun conservativeUtf8Length(text: String): Int {
        var bytes = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val units = Character.charCount(cp)
            bytes += if (text[i].isSurrogate() && units == 1) 3 else utf8LengthOfCodePoint(cp)
            i += units
        }
        return bytes
    }

    /**
     * Replaces every unpaired UTF-16 surrogate with `_`. Such a sequence can be neither encoded to
     * UTF-8 nor persisted as a valid filesystem name, so it is folded into a single-byte
     * placeholder before any byte budget is measured.
     */
    private fun replaceUnpairedSurrogates(text: String): String {
        if (text.none { it.isSurrogate() }) return text
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (ch.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate()) {
                out.append(ch).append(text[i + 1])
                i += 2
            } else if (ch.isSurrogate()) {
                out.append('_')
                i++
            } else {
                out.append(ch)
                i++
            }
        }
        return out.toString()
    }

    /**
     * Sanitizes a filename for safe storage under the local app-private cache directory.
     */
    fun sanitizeLocalFilename(filename: String, fallbackKey: String, isPdf: Boolean): String {
        val base = filename.trim()
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .replace(UNSAFE_LOCAL_FILENAME_CHARS, "_")
            .let(::replaceUnpairedSurrogates)
            .trim()
            .trimStart('.')
            .trimEnd('.')
            .trim()

        val fallbackExt = if (isPdf) ".pdf" else ".bin"
        if (base.isEmpty() || base == "." || base == "..") {
            return "$fallbackKey$fallbackExt"
        }

        return truncateUtf8PreservingExtension(base, MAX_LOCAL_FILENAME_BYTES)
    }

    /**
     * Defense-in-depth canonical path verification ensuring [target] stays strictly inside [rootDir].
     */
    fun ensureWithinDirectory(rootDir: File, target: File): File {
        val canonicalRoot = rootDir.canonicalFile
        val canonicalTarget = target.canonicalFile
        val rootPrefix = canonicalRoot.path.let { if (it.endsWith(File.separator)) it else "$it${File.separator}" }
        require(canonicalTarget.path.startsWith(rootPrefix)) {
            "Resolved path escapes allowed root directory"
        }
        return canonicalTarget
    }

    /**
     * Resolves `<rootDir>/<safeKey>` for a per-attachment local directory and requires the key
     * directory itself to be a real directory reached without traversing a symlink. The root
     * directory may itself be a user-configured symlink (it is canonicalized first), but a key
     * directory that is a symlink to another key's directory must not be reused as this key's
     * directory.
     */
    fun canonicalKeyDirectory(rootDir: File, safeKey: String): File {
        require(
            safeKey.isNotEmpty() &&
                safeKey != "." &&
                safeKey != ".." &&
                !safeKey.contains('/') &&
                !safeKey.contains('\\') &&
                !safeKey.contains('\u0000')
        ) {
            "Invalid key directory segment"
        }
        val canonicalRoot = rootDir.canonicalFile
        val rootPrefix = canonicalRoot.path.let {
            if (it.endsWith(File.separator)) it else "$it${File.separator}"
        }
        val lexical = File(canonicalRoot, safeKey).absoluteFile.normalize()
        val resolved = lexical.canonicalFile
        require(resolved.path == lexical.path) {
            "Key directory must not resolve through a symlink"
        }
        require(resolved.path.startsWith(rootPrefix)) {
            "Resolved key directory escapes allowed root"
        }
        require(resolved.isDirectory) {
            "Key directory is not a directory"
        }
        return resolved
    }

    private fun isUnreservedRfc3986(b: Int): Boolean {
        return (b in 'A'.code..'Z'.code) ||
            (b in 'a'.code..'z'.code) ||
            (b in '0'.code..'9'.code) ||
            b == '-'.code ||
            b == '.'.code ||
            b == '_'.code ||
            b == '~'.code
    }

    /**
     * Truncates [name] so its UTF-8 encoding fits [maxBytes], keeping an extension of 2..12
     * UTF-16 units when present and never splitting a code point. The caller passes [name] through
     * [replaceUnpairedSurrogates] first, so the early return sees only valid pairs; the truncation
     * loop still counts a lone surrogate as three bytes conservatively.
     */
    private fun truncateUtf8PreservingExtension(name: String, maxBytes: Int): String {
        if (conservativeUtf8Length(name) <= maxBytes) return name
        val dotIdx = name.lastIndexOf('.')
        val hasExt = dotIdx > 0 && (name.length - dotIdx) in 2..12
        val ext = if (hasExt) name.substring(dotIdx) else ""
        val extBytes = conservativeUtf8Length(ext)
        val stemBudget = (maxBytes - extBytes).coerceAtLeast(16)
        val stem = if (hasExt) name.substring(0, dotIdx) else name
        val sb = StringBuilder()
        var used = 0
        var i = 0
        while (i < stem.length) {
            val cp = stem.codePointAt(i)
            val n = Character.charCount(cp)
            val bytes = if (stem[i].isSurrogate() && n == 1) 3 else utf8LengthOfCodePoint(cp)
            if (used + bytes > stemBudget) break
            sb.appendCodePoint(cp)
            used += bytes
            i += n
        }
        val trimmedStem = sb.toString().trimEnd('.', ' ').ifEmpty { "file" }
        return "$trimmedStem$ext"
    }
}

@Serializable
data class GraphDriveItemDto(
    @SerialName("id") val id: String = "",
    @SerialName("name") val name: String = "",
    @SerialName("size") val size: Long = 0L,
    @SerialName("eTag") val eTag: String? = null,
    @SerialName("file") val file: GraphFileFacetDto? = null,
    @SerialName("folder") val folder: GraphFolderFacetDto? = null,
    @SerialName("@microsoft.graph.downloadUrl") val downloadUrl: String? = null
)

@Serializable
data class GraphFileFacetDto(
    @SerialName("mimeType") val mimeType: String? = null
)

@Serializable
data class GraphFolderFacetDto(
    @SerialName("childCount") val childCount: Int? = null
)

@Serializable
data class GraphChildrenResponseDto(
    @SerialName("value") val value: List<GraphDriveItemDto> = emptyList()
)

/**
 * Why automatic attachment matching refused to pick a file (contract §5.1). Carried by
 * [GraphResolveResult.NotFound] so the caller/UI can tell "ambiguous", "wrong name only",
 * "no PDF in folder", "empty filename" apart instead of showing one generic not-found message.
 */
internal enum class AttachmentMatchFailureReason {
    EMPTY_FILENAME,
    FOLDER_NOT_FILE,
    FOLDER_MISSING,
    NO_CANDIDATES,
    WRONG_NAME_ONLY,
    NON_PDF_ONLY,
    AMBIGUOUS,
    INVALID_PATH
}

/** Naming relation between the expected filename and a candidate name (contract §1.3). */
internal enum class NameMatchRank {
    /** NFC-exact name (case sensitive). */
    R1,

    /** NFC + trim + lowercase equality (typically case-only differences). */
    R2,

    /** Same suffix AND equivalent (normalized-equal) stems; safe for automatic selection. */
    R3,

    /**
     * Same suffix AND one stem contains the other (the legacy "similar name" relation). R4 is
     * evidence that a file is *related*, never proof that it is the expected file: automatic
     * selection must refuse it with [AttachmentMatchFailureReason.WRONG_NAME_ONLY].
     */
    R4,

    /** No name evidence. */
    NONE
}

/**
 * Data-source neutral candidate for attachment-name matching. Shared by the Graph `/children`
 * selector and (once it is wired up) the SAF local-mirror selector, so both apply identical rules.
 */
internal data class MatchCandidate(
    val id: String,
    val name: String,
    val sizeBytes: Long,
    val isFolder: Boolean,
    val mimeType: String?
)

internal sealed interface MatchOutcome {
    data class Selected(val candidate: MatchCandidate) : MatchOutcome

    /**
     * [candidateNames] is populated for [AttachmentMatchFailureReason.WRONG_NAME_ONLY] so the UI
     * can name the files that were found but refused instead of showing a generic message.
     */
    data class NoMatch(
        val reason: AttachmentMatchFailureReason,
        val candidateNames: List<String> = emptyList()
    ) : MatchOutcome
}

/**
 * Pure, deterministic attachment-name matcher implementing the rules in the "附件匹配" section of
 * `docs/architecture.md`: automatic selection acts only on R1-R3 and refuses the merely similar
 * R4, while cache reuse accepts R1-R4 so an old `Paper_v2.pdf` stays usable offline.
 *
 * All callers share one relation table ([relationRank]): R1 (NFC exact), R2 (NFC + case-folded
 * exact), R3 (same suffix + equivalent normalized stems) and R4 (same suffix + stem *containment*,
 * e.g. `Paper_v2.pdf` for `Paper.pdf`).
 *
 * - [rankForSelection] exposes the full relation; automatic selection must act only on R1-R3 and
 *   refuse R4, which is merely "similar" and must never open silently (the selection path does
 *   that refusal explicitly, so the refusal reason can name the similar candidates).
 * - [rankForCache] (alias [rank]) accepts R1-R4 as evidence for an already downloaded file so a
 *   legacy `Paper_v2.pdf` stays usable offline. It is a separate entry point on purpose: cache
 *   compatibility must survive a future tightening of the selection policy.
 *
 * There is NO size/recency/first-item fallback: when R1/R2/R3 have zero candidates the result is
 * [AttachmentMatchFailureReason.WRONG_NAME_ONLY] carrying the actual candidate names, never the
 * largest similar file. When a selectable rank has more than one candidate the result is
 * [AttachmentMatchFailureReason.AMBIGUOUS]. Candidates must already be folders-free, non-hidden
 * and non-empty; this function re-checks those bounds defensively so data sources cannot bypass
 * them.
 */
internal object AttachmentNameMatcher {

    private const val MIN_STEM_CODE_POINTS = 2
    private const val MAX_MESSAGE_CANDIDATES = 3

    /**
     * Relation between the expected and the candidate name (R1-R4, or NONE).
     *
     * Single source of truth for both policies. Callers that select automatically must still refuse
     * [NameMatchRank.R4]; cache compatibility accepts it.
     */
    private fun relationRank(expectedName: String, candidateName: String): NameMatchRank {
        if (expectedName.isEmpty() || candidateName.isEmpty()) return NameMatchRank.NONE

        if (nfc(expectedName) == nfc(candidateName)) return NameMatchRank.R1
        if (normalize(expectedName) == normalize(candidateName)) return NameMatchRank.R2

        val expectedExt = extensionOf(expectedName) ?: return NameMatchRank.NONE
        val candidateExt = extensionOf(candidateName) ?: return NameMatchRank.NONE
        if (!expectedExt.equals(candidateExt, ignoreCase = true)) return NameMatchRank.NONE

        val normalizedExpectedStem = normalize(stemOf(expectedName))
        val normalizedCandidateStem = normalize(stemOf(candidateName))
        if (normalizedExpectedStem.isEmpty() || normalizedCandidateStem.isEmpty()) {
            return NameMatchRank.NONE
        }
        // Same suffix + equivalent stem: the safe "same title, formatting-only difference" rule.
        if (normalizedExpectedStem == normalizedCandidateStem) return NameMatchRank.R3

        val expectedStemCodePoints = normalizedExpectedStem.codePointCount(0, normalizedExpectedStem.length)
        val candidateStemCodePoints = normalizedCandidateStem.codePointCount(0, normalizedCandidateStem.length)
        if (minOf(expectedStemCodePoints, candidateStemCodePoints) < MIN_STEM_CODE_POINTS) {
            return NameMatchRank.NONE
        }

        val stemContains = normalizedExpectedStem.contains(normalizedCandidateStem) ||
            normalizedCandidateStem.contains(normalizedExpectedStem)
        return if (stemContains) NameMatchRank.R4 else NameMatchRank.NONE
    }

    /**
     * Full relation used by every automatic selection (Graph `/children`, SAF, mirror). Returns R4
     * too; the selection path refuses R4 explicitly so it can report the similar candidates.
     */
    fun rankForSelection(expectedName: String, candidateName: String): NameMatchRank =
        relationRank(expectedName, candidateName)

    /**
     * Cache-compatibility relation (contract §6.4). R1/R2/R3/R4 all count as evidence for an
     * already cached file, preserving offline access to legacy R3/R4 downloads. Selection never uses
     * this wider acceptance.
     */
    fun rankForCache(expectedName: String, candidateName: String): NameMatchRank =
        relationRank(expectedName, candidateName)

    /** Legacy alias retained for existing cache/mirror callers; same policy as [rankForCache]. */
    fun rank(expectedName: String, candidateName: String): NameMatchRank =
        rankForCache(expectedName, candidateName)

    /**
     * Selects the single, name-verified candidate. [requirePdf] filters non-PDF files out of the
     * selection pool for PDF attachments but still lets the caller distinguish
     * [AttachmentMatchFailureReason.NON_PDF_ONLY] from [AttachmentMatchFailureReason.NO_CANDIDATES],
     * which is why non-PDF candidates must be passed in rather than filtered by the caller.
     * It defaults to inferring PDF-ness from the expected extension so the two-argument form
     * behaves correctly for the common `*.pdf` case; callers that know the attachment type
     * (including `contentType == application/pdf` with a non-`.pdf` filename) pass
     * `attachment.isPdf()` explicitly.
     */
    fun selectUnique(
        expectedName: String,
        candidates: List<MatchCandidate>,
        requirePdf: Boolean = expectedName.trim().endsWith(".pdf", ignoreCase = true)
    ): MatchOutcome {
        val expected = expectedName.trim()
        if (expected.isEmpty()) {
            return MatchOutcome.NoMatch(AttachmentMatchFailureReason.EMPTY_FILENAME)
        }

        val seenIds = HashSet<String>()
        val eligibleFiles = ArrayList<MatchCandidate>(candidates.size)
        for (candidate in candidates) {
            if (candidate.isFolder) continue
            if (candidate.name.isBlank() || candidate.name.startsWith(".")) continue
            if (candidate.sizeBytes <= 0L) continue
            if (candidate.id.isNotBlank() && !seenIds.add(candidate.id)) continue
            eligibleFiles += candidate
        }

        val pool = if (requirePdf) eligibleFiles.filter { isPdfLike(it) } else eligibleFiles
        if (pool.isEmpty()) {
            val reason = if (requirePdf && eligibleFiles.isNotEmpty()) {
                AttachmentMatchFailureReason.NON_PDF_ONLY
            } else {
                AttachmentMatchFailureReason.NO_CANDIDATES
            }
            return MatchOutcome.NoMatch(reason)
        }

        selectByRank(pool, expected, NameMatchRank.R1)?.let { return it }
        selectByRank(pool, expected, NameMatchRank.R2)?.let { return it }
        selectByRank(pool, expected, NameMatchRank.R3)?.let { return it }

        // R4 (stem containment) and NONE are never selected: a similar name is not proof. Report
        // the actual candidates so the UI can show what was found and why it is unusable.
        return MatchOutcome.NoMatch(
            reason = AttachmentMatchFailureReason.WRONG_NAME_ONLY,
            candidateNames = pool.map { it.name }
        )
    }

    /** Returns the single match for [rank], null when the rank has no candidate, or a failure. */
    private fun selectByRank(
        pool: List<MatchCandidate>,
        expected: String,
        rankWanted: NameMatchRank
    ): MatchOutcome? {
        val matches = pool.filter { rankForSelection(expected, it.name) == rankWanted }
        return when {
            matches.size == 1 -> MatchOutcome.Selected(matches.single())
            matches.size > 1 -> MatchOutcome.NoMatch(AttachmentMatchFailureReason.AMBIGUOUS)
            else -> null
        }
    }

    /**
     * User-facing candidate list for a refused similar-name match. Bounded so a folder with many
     * PDFs cannot blow up the inline failure banner; names are file names, never URLs.
     */
    fun formatCandidateNamesForMessage(names: List<String>, strings: AppStrings): String {
        val distinct = names.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()
        val shown = distinct.take(MAX_MESSAGE_CANDIDATES)
        val suffix = if (distinct.size > shown.size) "…" else ""
        return shown.joinToString(strings[R.string.data_onedrive_graph_candidate_list_separator]) + suffix
    }

    private fun isPdfLike(candidate: MatchCandidate): Boolean =
        extensionOf(candidate.name) == "pdf" ||
            candidate.mimeType.equals("application/pdf", ignoreCase = true)

    /** Last `.` suffix lowercased; null when the dot is leading, trailing, or absent. */
    private fun extensionOf(name: String): String? {
        val idx = name.lastIndexOf('.')
        if (idx <= 0 || idx == name.lastIndex) return null
        return name.substring(idx + 1).lowercase(Locale.ROOT)
    }

    private fun stemOf(name: String): String {
        val idx = name.lastIndexOf('.')
        return if (idx <= 0 || idx == name.lastIndex) name else name.substring(0, idx)
    }

    private fun nfc(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFC)

    private fun normalize(value: String): String = nfc(value.trim()).lowercase(Locale.ROOT)
}

internal sealed interface GraphResolveResult {
    data class Found(val item: GraphDriveItemDto) : GraphResolveResult
    data class NotFound(
        val message: String,
        val reason: AttachmentMatchFailureReason? = null,
        /** Actual files found and refused (WRONG_NAME_ONLY); empty for path-level failures. */
        val candidateNames: List<String> = emptyList()
    ) : GraphResolveResult
    data object Unauthorized : GraphResolveResult
    data class Error(
        val httpCode: Int?,
        val message: String,
        val retryAfterSeconds: Long? = null,
        val pathError: OneDrivePathError? = null
    ) : GraphResolveResult
}

/**
 * Outcome of the exact-path-404 `/children` fallback: the single name-verified item, or the reason
 * automatic selection refused (ambiguous / wrong name only / non-PDF only / no candidates).
 */
internal sealed interface ChildSelection {
    data class Selected(val item: GraphDriveItemDto) : ChildSelection
    data class NoMatch(
        val reason: AttachmentMatchFailureReason,
        val candidateNames: List<String> = emptyList()
    ) : ChildSelection
}

internal class ActiveDownloadHandle(
    val attachmentKey: String
) {
    private val lock = Any()
    @Volatile
    var isCancelled: Boolean = false
        private set
    private var activeCall: Call? = null
    @Volatile
    var partFile: File? = null

    fun attachCall(call: Call) {
        val shouldCancel: Boolean
        synchronized(lock) {
            shouldCancel = isCancelled
            activeCall = if (shouldCancel) null else call
        }
        if (shouldCancel) {
            call.cancel()
            throw DownloadCancelledException(attachmentKey)
        }
    }

    fun clearCall(call: Call) {
        synchronized(lock) {
            if (activeCall === call) {
                activeCall = null
            }
        }
    }

    fun cancel() {
        val callToCancel: Call?
        synchronized(lock) {
            isCancelled = true
            callToCancel = activeCall
            activeCall = null
        }
        callToCancel?.cancel()
        partFile?.let { file ->
            runCatching { if (file.exists()) file.delete() }
        }
    }
}

/**
 * Low-level Microsoft Graph OneDrive read-only client implementing:
 * 1. Primary O(1) direct lookup: `GET {v1BaseUrl}me/drive/root:/{basePath}/{attachmentKey}/{encodedFilename}`.
 *    A 200 response that is a file is final; a 200 response that is a folder is
 *    [AttachmentMatchFailureReason.FOLDER_NOT_FILE] and must NOT fall back to `/children`.
 * 2. 404 fallback: `GET {v1BaseUrl}me/drive/root:/{basePath}/{attachmentKey}:/children`, then
 *    [AttachmentNameMatcher]: hidden dot-files/folders/empty files are discarded and the file is
 *    chosen ONLY when its name has an R1/R2/R3 relation to the expected filename and that rank has
 *    exactly one candidate. R4 (same suffix + stem containment) and NONE are refused with
 *    [AttachmentMatchFailureReason.WRONG_NAME_ONLY] plus the actual candidate names; there is no
 *    size or "largest similar file" fallback. Ambiguous or name-less folders fail with a
 *    distinguishable [AttachmentMatchFailureReason].
 * 3. Streaming binary download via `@microsoft.graph.downloadUrl` (or fallback `/me/drive/items/{id}/content`)
 *    into a `.part` temporary file with real-time byte progress and immediate cancellation.
 */
class OneDriveGraphClient(
    okHttpClient: OkHttpClient = OkHttpClient(),
    graphBaseUrl: String = DEFAULT_GRAPH_BASE_URL,
    private val strings: AppStrings
) {
    internal val v1BaseUrl: String = normalizeGraphV1BaseUrl(graphBaseUrl)
    private val parsedBaseUrl = v1BaseUrl.toHttpUrlOrNull()
    private val graphOriginHost: String? = parsedBaseUrl?.host
    private val graphOriginPort: Int = parsedBaseUrl?.port ?: 443
    private val requireHttps: Boolean = v1BaseUrl.startsWith("https://", ignoreCase = true)
    private val isLocalLoopbackTestBase: Boolean = !requireHttps &&
        (graphOriginHost.equals("localhost", ignoreCase = true) || graphOriginHost == "127.0.0.1")

    internal val graphHttpClient: OkHttpClient = okHttpClient.newBuilder()
        .cookieJar(CookieJar.NO_COOKIES)
        .authenticator(Authenticator.NONE)
        // "Read-only" must not rest on the three call sites below remembering to build a GET. The
        // application interceptor refuses anything but GET as the request was built; the network
        // interceptor refuses it again after every application interceptor of the base client and
        // on each redirect hop, so a Bearer token can never leave with a mutating method.
        .addInterceptor(GraphReadOnlyInterceptor())
        .addNetworkInterceptor(GraphReadOnlyInterceptor())
        .addNetworkInterceptor(
            BearerHostGuardInterceptor(
                allowedGraphHost = graphOriginHost,
                allowedGraphPort = graphOriginPort,
                requireHttps = requireHttps
            )
        )
        .apply {
            if (requireHttps) {
                connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
            }
        }
        .build()

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    internal fun buildDirectItemUrl(
        basePath: String,
        attachmentKey: String,
        filename: String
    ): String {
        val encodedBase = OneDrivePathEncoder.encodeRelativePath(basePath)
        val safeKey = OneDrivePathEncoder.validateAttachmentKey(attachmentKey)
        val safeFilename = OneDrivePathEncoder.validateRemoteFilename(filename)
        val encodedKey = OneDrivePathEncoder.encodeSegment(safeKey)
        val encodedFilename = OneDrivePathEncoder.encodeSegment(safeFilename)
        return "${v1BaseUrl}me/drive/root:/$encodedBase/$encodedKey/$encodedFilename"
    }

    internal fun buildChildrenUrl(
        basePath: String,
        attachmentKey: String
    ): String {
        val encodedBase = OneDrivePathEncoder.encodeRelativePath(basePath)
        val safeKey = OneDrivePathEncoder.validateAttachmentKey(attachmentKey)
        val encodedKey = OneDrivePathEncoder.encodeSegment(safeKey)
        return "${v1BaseUrl}me/drive/root:/$encodedBase/$encodedKey:/children"
    }

    internal fun buildItemContentUrl(itemId: String): String {
        val trimmed = itemId.trim()
        if (trimmed.isEmpty() ||
            trimmed == "." ||
            trimmed == ".." ||
            trimmed.contains('/') ||
            trimmed.contains('\\') ||
            trimmed.contains('\u0000')
        ) {
            throw InvalidOneDrivePathException(OneDrivePathError.INVALID_ITEM_ID)
        }
        return "${v1BaseUrl}me/drive/items/${OneDrivePathEncoder.encodeSegment(trimmed)}/content"
    }

    /**
     * Resolves the remote [GraphDriveItemDto] using two-stage O(1) lookup.
     */
    internal fun resolveDriveItem(
        accessToken: String,
        basePath: String,
        attachment: AttachmentEntity,
        handle: ActiveDownloadHandle
    ): GraphResolveResult {
        val safeKey = try {
            OneDrivePathEncoder.validateAttachmentKey(attachment.key)
        } catch (e: InvalidOneDrivePathException) {
            return GraphResolveResult.Error(null, e.userMessage(strings), pathError = e.reason)
        } catch (_: IllegalArgumentException) {
            return GraphResolveResult.Error(
                null,
                strings[R.string.data_onedrive_graph_match_invalid_path]
            )
        }

        val normalizedFilename = attachment.filename.trim()
        if (normalizedFilename.isNotEmpty()) {
            val directUrl = try {
                buildDirectItemUrl(basePath, safeKey, normalizedFilename)
            } catch (e: InvalidOneDrivePathException) {
                return GraphResolveResult.Error(null, e.userMessage(strings), pathError = e.reason)
            } catch (_: IllegalArgumentException) {
                return GraphResolveResult.Error(
                    null,
                    strings[R.string.data_onedrive_graph_match_invalid_path]
                )
            }

            when (val directResult = fetchSingleItem(directUrl, accessToken, handle)) {
                is GraphResolveResult.Found -> return directResult
                is GraphResolveResult.Unauthorized -> return directResult
                is GraphResolveResult.NotFound -> {
                    if (directResult.reason == AttachmentMatchFailureReason.FOLDER_NOT_FILE) {
                        // The exact path exists but is a folder: that is a terminal failure, not a
                        // reason to start guessing inside /children (contract §3.2 / E4).
                        return directResult
                    }
                    runCatching { Log.d(TAG, "Direct path returned 404; falling back to /children") }
                }
                is GraphResolveResult.Error -> return directResult
            }
        }

        val childrenUrl = try {
            buildChildrenUrl(basePath, safeKey)
        } catch (e: InvalidOneDrivePathException) {
            return GraphResolveResult.Error(null, e.userMessage(strings), pathError = e.reason)
        } catch (_: IllegalArgumentException) {
            return GraphResolveResult.Error(
                null,
                strings[R.string.data_onedrive_graph_match_invalid_path]
            )
        }

        return fetchBestChild(childrenUrl, accessToken, attachment, handle)
    }

    /**
     * Streams binary content into [partFile] and reports live byte progress.
     * NEVER logs pre-signed `@microsoft.graph.downloadUrl` or `Authorization` headers.
     */
    internal suspend fun downloadToPartFile(
        item: GraphDriveItemDto,
        accessToken: String,
        partFile: File,
        handle: ActiveDownloadHandle,
        forceContentEndpoint: Boolean = false,
        onProgress: (bytesRead: Long, totalBytes: Long) -> Unit,
        prefetchReservation: PrefetchBudgetReservation? = null
    ): Long {
        val candidatePreSigned = item.downloadUrl?.trim()
        val hasPreAuthUrl = !forceContentEndpoint && isUsablePreSignedDownloadUrl(candidatePreSigned)
        if (!forceContentEndpoint && !candidatePreSigned.isNullOrBlank() && !hasPreAuthUrl) {
            runCatching {
                Log.w(TAG, "Rejected non-compliant pre-signed downloadUrl; falling back to authenticated /content")
            }
        }
        val downloadUrl = if (hasPreAuthUrl) {
            candidatePreSigned!!
        } else {
            buildItemContentUrl(item.id)
        }

        val requestBuilder = Request.Builder()
            .url(downloadUrl)
            .get()
        // Pre-authenticated Azure/OneDrive download URLs must NOT receive a Graph Bearer header.
        if (!hasPreAuthUrl) {
            requestBuilder.header("Authorization", "Bearer $accessToken")
        }

        val call = graphHttpClient.newCall(requestBuilder.build())
        handle.partFile = partFile
        handle.attachCall(call)

        return try {
            call.execute().use { response ->
                if (hasPreAuthUrl && (response.code == 401 || response.code == 403)) {
                    throw PreSignedUrlExpiredException(response.code)
                }
                if (response.code == 401 && !hasPreAuthUrl) {
                    throw GraphUnauthorizedException()
                }
                if (!response.isSuccessful) {
                    throw GraphDownloadHttpException(response.code, parseRetryAfterSeconds(response))
                }
                val body = response.body
                    ?: throw IOException("OneDrive file download returned empty body")
                val totalBytes = body.contentLength().takeIf { it > 0L }
                    ?: item.size.takeIf { it > 0L }
                    ?: -1L

                onProgress(0L, totalBytes)

                var bytesRead = 0L
                var lastReportedBytes = 0L
                var lastReportTimeMs = System.nanoTime() / 1_000_000L
                val buffer = ByteArray(STREAM_BUFFER_SIZE)

                body.byteStream().use { input ->
                    FileOutputStream(partFile).use { output ->
                        while (true) {
                            if (handle.isCancelled) {
                                throw DownloadCancelledException(handle.attachmentKey)
                            }
                            currentCoroutineContext().ensureActive()

                            val read = input.read(buffer)
                            if (read == -1) break
                            if (read > 0) {
                                if (prefetchReservation != null && !prefetchReservation.reserve(read.toLong())) {
                                    throw PrefetchBudgetExceededException(handle.attachmentKey)
                                }
                                output.write(buffer, 0, read)
                                bytesRead += read
                                val nowMs = System.nanoTime() / 1_000_000L
                                if (bytesRead - lastReportedBytes >= PROGRESS_BYTE_STEP ||
                                    nowMs - lastReportTimeMs >= PROGRESS_INTERVAL_MS
                                ) {
                                    onProgress(bytesRead, totalBytes)
                                    lastReportedBytes = bytesRead
                                    lastReportTimeMs = nowMs
                                }
                            }
                        }
                        output.flush()
                    }
                }

                if (handle.isCancelled) {
                    throw DownloadCancelledException(handle.attachmentKey)
                }

                onProgress(bytesRead, if (totalBytes > 0L) totalBytes else bytesRead)
                bytesRead
            }
        } finally {
            handle.clearCall(call)
        }
    }

    private fun isUsablePreSignedDownloadUrl(raw: String?): Boolean {
        if (raw.isNullOrBlank()) return false
        if (isAcceptablePreSignedDownloadUrl(raw)) return true
        // Allow same-origin MockWebServer HTTP download URLs ONLY when this client itself was
        // initialized against a non-HTTPS loopback test server (impossible with production Graph URL).
        if (isLocalLoopbackTestBase) {
            val trimmed = raw.trim()
            if (trimmed.length > MAX_DOWNLOAD_URL_LENGTH ||
                trimmed.any { it.code < 0x20 || it.code == 0x7F }
            ) {
                return false
            }
            val parsed = trimmed.toHttpUrlOrNull() ?: return false
            return parsed.host.equals(graphOriginHost, ignoreCase = true) &&
                parsed.port == graphOriginPort &&
                parsed.username.isEmpty() &&
                parsed.password.isEmpty()
        }
        return false
    }

    private fun fetchSingleItem(
        url: String,
        accessToken: String,
        handle: ActiveDownloadHandle
    ): GraphResolveResult {
        val request = Request.Builder()
            .url(url)
            .get()
            .header("Authorization", "Bearer $accessToken")
            .header("Accept", "application/json")
            .build()

        val call = graphHttpClient.newCall(request)
        handle.attachCall(call)
        return try {
            call.execute().use { response ->
                when (response.code) {
                    200 -> {
                        val raw = response.body?.string().orEmpty()
                        val item = runCatching {
                            json.decodeFromString(GraphDriveItemDto.serializer(), raw)
                        }.getOrElse {
                            return GraphResolveResult.Error(null, strings[R.string.data_onedrive_graph_metadata_parse_failed])
                        }
                        if (item.folder != null) {
                            GraphResolveResult.NotFound(
                                message = strings[R.string.data_onedrive_graph_path_is_folder],
                                reason = AttachmentMatchFailureReason.FOLDER_NOT_FILE
                            )
                        } else {
                            GraphResolveResult.Found(item)
                        }
                    }
                    401 -> GraphResolveResult.Unauthorized
                    404 -> GraphResolveResult.NotFound(strings[R.string.data_onedrive_graph_pdf_not_found])
                    else -> GraphResolveResult.Error(
                        httpCode = response.code,
                        message = strings[R.string.data_onedrive_graph_file_info_failed],
                        retryAfterSeconds = parseRetryAfterSeconds(response)
                    )
                }
            }
        } finally {
            handle.clearCall(call)
        }
    }

    private fun fetchBestChild(
        url: String,
        accessToken: String,
        attachment: AttachmentEntity,
        handle: ActiveDownloadHandle
    ): GraphResolveResult {
        val request = Request.Builder()
            .url(url)
            .get()
            .header("Authorization", "Bearer $accessToken")
            .header("Accept", "application/json")
            .build()

        val call = graphHttpClient.newCall(request)
        handle.attachCall(call)
        return try {
            call.execute().use { response ->
                when (response.code) {
                    200 -> {
                        val raw = response.body?.string().orEmpty()
                        val children = runCatching {
                            json.decodeFromString(GraphChildrenResponseDto.serializer(), raw).value
                        }.getOrElse {
                            return GraphResolveResult.Error(null, strings[R.string.data_onedrive_graph_children_parse_failed])
                        }
                        val selection = selectBestChildOutcome(children, attachment)
                        when (selection) {
                            is ChildSelection.Selected -> GraphResolveResult.Found(selection.item)
                            is ChildSelection.NoMatch -> {
                                runCatching {
                                    Log.d(TAG, "children selection failed: reason=${selection.reason}")
                                }
                                GraphResolveResult.NotFound(
                                    message = matchFailureMessage(
                                        reason = selection.reason,
                                        isPdf = attachment.isPdf(),
                                        candidateNames = selection.candidateNames,
                                        strings = strings
                                    ),
                                    reason = selection.reason,
                                    candidateNames = selection.candidateNames
                                )
                            }
                        }
                    }
                    401 -> GraphResolveResult.Unauthorized
                    404 -> GraphResolveResult.NotFound(
                        message = strings[R.string.data_onedrive_graph_attachment_folder_missing],
                        reason = AttachmentMatchFailureReason.FOLDER_MISSING
                    )
                    else -> GraphResolveResult.Error(
                        httpCode = response.code,
                        message = strings[R.string.data_onedrive_graph_folder_contents_failed],
                        retryAfterSeconds = parseRetryAfterSeconds(response)
                    )
                }
            }
        } finally {
            handle.clearCall(call)
        }
    }

    companion object {
        private const val TAG = "OneDriveGraphClient"
        const val DEFAULT_GRAPH_BASE_URL = "https://graph.microsoft.com/v1.0/"
        private const val STREAM_BUFFER_SIZE = 16 * 1024
        // Progress is pushed to a StateFlow that every list row may observe; each report copies the
        // whole `downloadStates` map and re-triggers composition, so reports are coalesced to at
        // most ~5 per second (200 ms) or every 512 KiB instead of ~160 per second at 10 MB/s.
        private const val PROGRESS_BYTE_STEP = 512 * 1024L
        private const val PROGRESS_INTERVAL_MS = 200L
        private const val MAX_DOWNLOAD_URL_LENGTH = 4096

        /** HTTP statuses Microsoft Graph uses for throttling; honour `Retry-After` on these. */
        internal val THROTTLE_HTTP_CODES = setOf(429, 503)

        /**
         * Parses a `Retry-After` header given as delay-seconds (the form Graph uses for 429/503).
         * HTTP-date values are deliberately ignored (return null) so callers fall back to their
         * own bounded default instead of depending on the device clock.
         */
        internal fun parseRetryAfterSeconds(response: Response): Long? =
            parseRetryAfterSeconds(response.header("Retry-After"))

        internal fun parseRetryAfterSeconds(headerValue: String?): Long? =
            headerValue?.trim()?.toLongOrNull()?.takeIf { it >= 0L }

        private val IPV4_LITERAL_REGEX = Regex("""^\d{1,3}(?:\.\d{1,3}){3}$""")
        private val BLOCKED_HOST_SUFFIXES = listOf(
            ".local",
            ".internal",
            ".localhost",
            ".lan",
            ".home.arpa",
            ".intranet",
            ".corp"
        )

        /**
         * Validates that a pre-signed `@microsoft.graph.downloadUrl` is strictly HTTPS, targets a
         * public FQDN (no IP literals, no localhost/private suffixes, no embedded credentials), and
         * stays within safe length/character bounds.
         */
        internal fun isAcceptablePreSignedDownloadUrl(raw: String): Boolean {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.length > MAX_DOWNLOAD_URL_LENGTH) return false
            if (trimmed.any { ch -> ch.code < 0x20 || ch.code == 0x7F }) return false
            val parsed = trimmed.toHttpUrlOrNull() ?: return false
            if (!parsed.isHttps) return false
            if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return false
            val host = parsed.host.trim().lowercase()
            if (host.isEmpty() || !host.contains('.')) return false
            if (host == "localhost" || host.contains(':') || host.startsWith("[")) return false
            if (IPV4_LITERAL_REGEX.matches(host)) return false
            if (BLOCKED_HOST_SUFFIXES.any { host.endsWith(it) }) return false
            return true
        }

        internal fun normalizeGraphV1BaseUrl(rawBaseUrl: String): String {
            val trimmed = rawBaseUrl.trim().trimEnd('/')
            return if (trimmed.endsWith("/v1.0", ignoreCase = true)) {
                "$trimmed/"
            } else {
                "$trimmed/v1.0/"
            }
        }

        /**
         * Selects the single name-verified file from `/children` results (contract §4.2).
         *
         * Folders, hidden dot-files (`.zotero-ft-cache`, `.zotero-reader-state`, `.zotero-sdt-cache`,
         * `.DS_Store`, …), blank names and zero-byte files are discarded. The remaining files are
         * ranked by [AttachmentNameMatcher.rankForSelection]: R1 NFC exact, R2 NFC+case-folded
         * exact, R3 same extension + equivalent stem. Only a rank with exactly one candidate
         * selects a file. R4 (stem containment, e.g. `Paper_v2.pdf` for `Paper.pdf`) is reported
         * as [AttachmentMatchFailureReason.WRONG_NAME_ONLY] together with the actual candidate
         * names; there is deliberately no size or "largest similar file" tie-break.
         */
        internal fun selectBestChildOutcome(
            children: List<GraphDriveItemDto>,
            attachment: AttachmentEntity
        ): ChildSelection {
            val candidates = children.map { item ->
                MatchCandidate(
                    id = item.id,
                    name = item.name,
                    sizeBytes = item.size,
                    isFolder = item.folder != null,
                    mimeType = item.file?.mimeType
                )
            }
            val outcome = AttachmentNameMatcher.selectUnique(
                expectedName = attachment.filename,
                candidates = candidates,
                requirePdf = attachment.isPdf()
            )
            return when (outcome) {
                is MatchOutcome.Selected -> {
                    // `candidates` is index-aligned with `children`; identity finds the exact item.
                    val index = candidates.indexOfFirst { it === outcome.candidate }
                    val item = children.getOrNull(index)
                    if (item != null) {
                        ChildSelection.Selected(item)
                    } else {
                        ChildSelection.NoMatch(AttachmentMatchFailureReason.NO_CANDIDATES)
                    }
                }
                is MatchOutcome.NoMatch ->
                    ChildSelection.NoMatch(outcome.reason, outcome.candidateNames)
            }
        }

        /**
         * Nullable thin wrapper kept for existing callers/tests. Prefer [selectBestChildOutcome]
         * when the failure reason matters; null means "no unique, name-verified file".
         */
        internal fun selectBestChildItem(
            children: List<GraphDriveItemDto>,
            attachment: AttachmentEntity
        ): GraphDriveItemDto? =
            (selectBestChildOutcome(children, attachment) as? ChildSelection.Selected)?.item

        /** User-facing message per failure reason (contract §5.3), no URLs or secrets. */
        internal fun matchFailureMessage(
            reason: AttachmentMatchFailureReason,
            isPdf: Boolean,
            candidateNames: List<String> = emptyList(),
            strings: AppStrings
        ): String = when (reason) {
            AttachmentMatchFailureReason.EMPTY_FILENAME ->
                strings[R.string.data_onedrive_graph_match_missing_filename]
            AttachmentMatchFailureReason.AMBIGUOUS ->
                strings[R.string.data_onedrive_graph_match_ambiguous]
            AttachmentMatchFailureReason.WRONG_NAME_ONLY -> buildString {
                append(
                    if (isPdf) {
                        strings[R.string.data_onedrive_graph_match_wrong_name_pdf]
                    } else {
                        strings[R.string.data_onedrive_graph_match_wrong_name_file]
                    }
                )
                if (candidateNames.isNotEmpty()) {
                    append(strings[R.string.data_onedrive_graph_match_candidates_prefix])
                    append(
                        AttachmentNameMatcher.formatCandidateNamesForMessage(
                            candidateNames,
                            strings
                        )
                    )
                    append(strings[R.string.data_onedrive_graph_match_sentence_end])
                }
            }
            AttachmentMatchFailureReason.NON_PDF_ONLY ->
                strings[R.string.data_onedrive_graph_match_no_pdf]
            AttachmentMatchFailureReason.NO_CANDIDATES ->
                strings[R.string.data_onedrive_graph_match_no_usable_file]
            AttachmentMatchFailureReason.FOLDER_NOT_FILE ->
                strings[R.string.data_onedrive_graph_match_path_is_folder]
            AttachmentMatchFailureReason.FOLDER_MISSING ->
                strings[R.string.data_onedrive_graph_match_attachment_folder_missing]
            AttachmentMatchFailureReason.INVALID_PATH ->
                strings[R.string.data_onedrive_graph_match_invalid_path]
        }
    }
}
