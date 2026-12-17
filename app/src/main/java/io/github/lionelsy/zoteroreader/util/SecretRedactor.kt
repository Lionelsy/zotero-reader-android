package io.github.lionelsy.zoteroreader.util

/**
 * Marker interface for application-owned exceptions whose [Throwable.message] is guaranteed to
 * contain only safe, user-facing static text (never raw HTTP bodies, tokens, API keys, or
 * pre-signed download URLs).
 */
interface SafeUserMessageException

/**
 * Centralized secret redaction and safe error-message utility.
 *
 * Pure Kotlin / JDK implementation (no Room, SharedPreferences, or coroutine dependencies) so it
 * can be called safely from exception handlers, network interceptors, and crash recorders.
 */
object SecretRedactor {

    const val REDACTED = "[REDACTED]"
    const val REDACTED_JWT = "[REDACTED_JWT]"
    const val REDACTED_EMAIL = "[REDACTED_EMAIL]"
    const val REDACTED_BASE64 = "[REDACTED_BASE64]"
    const val REDACTED_PATH = "[REDACTED_PATH]"

    private val DATA_BASE64_REGEX = Regex(
        """(?i)data:[a-z0-9.+-]+/[a-z0-9.+-]+(?:;[a-z0-9._-]+=[a-z0-9._-]+)*;base64,[A-Za-z0-9+/=_-]{16,}"""
    )

    private val HEADER_LINE_REGEX = Regex(
        """(?im)^([ \t]*(?:Authorization|Proxy-Authorization|Zotero-API-Key|X-API-Key|Cookie|Set-Cookie)[ \t]*:[ \t]*)(?![ \t]*\[REDACTED(?:_[A-Z0-9]+)?\]).+$"""
    )

    private val INLINE_HEADER_REGEX = Regex(
        """(?i)\b(Authorization|Proxy-Authorization|Zotero-API-Key|X-API-Key|Cookie|Set-Cookie)\s*([:=])\s*(?!\s*\[REDACTED(?:_[A-Z0-9]+)?\])(?:(?:Bearer|Basic)\s+)?[^\s,;\r\n"']+"""
    )

    private val BEARER_OR_BASIC_REGEX = Regex(
        """(?i)\b(Bearer|Basic)\s+(?!\s*\[REDACTED(?:_[A-Z0-9]+)?\])[A-Za-z0-9._~+/=-]{4,}"""
    )

    private val JWT_REGEX = Regex(
        """\beyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\b"""
    )

    private val QUERY_PARAM_REGEX = Regex(
        """(?i)([?&#](?:access_token|refresh_token|id_token|token|sig|signature|tempauth|auth|code|code_verifier|state|session_state|api_key|apikey|zotero_api_key|key|sas|se|sp|sv|sr|skt|ske|sks|skv|skoid|sktid)=)(?!\[REDACTED(?:_[A-Z0-9]+)?\])([^&#\s"')<>\]]+)"""
    )

    private val JSON_SECRET_REGEX = Regex(
        """(?i)("(?:api_?key|zotero_?api_?key|zoteroApiKey|access_?token|accessToken|refresh_?token|refreshToken|id_?token|idToken|client_?secret|clientSecret|code_?verifier|codeVerifier|oauth_?state|oneDriveAccessToken|oneDriveRefreshToken|password|passwd|secret|tempauth|signature|authorization)"\s*:\s*)"(?!\[REDACTED(?:_[A-Z0-9]+)?\])[^"\r\n]*"?"""
    )

    private val KV_SECRET_REGEX = Regex(
        """(?i)\b(api_?key|zotero_?api_?key|zoteroApiKey|access_?token|accessToken|refresh_?token|refreshToken|id_?token|idToken|client_?secret|clientSecret|code_?verifier|codeVerifier|oauth_?state|oneDriveAccessToken|oneDriveRefreshToken|password|passwd|secret|tempauth)\s*([=:])\s*(?!\s*\[REDACTED(?:_[A-Z0-9]+)?\])([^\s&,;)"'\]>]+)"""
    )

    private val EMAIL_REGEX = Regex(
        """\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}\b"""
    )

    /**
     * Left boundary for paths that must not be matched inside a relative path segment.
     * Deliberately excludes `/` so a leading path separator still matches.
     */
    private const val PATH_LEFT_BOUNDARY = """(?<![\p{L}\p{N}_.-])"""

    /**
     * Remainder of a file-system path or URI. Spaces, CJK text, and parentheses are allowed
     * (attachment filenames commonly contain them); a closing parenthesis is only consumed when
     * followed by another non-whitespace path character, preserving surrounding parentheses.
     * Colons terminate the path so diagnostic reasons such as ": open failed: EACCES" survive.
     * A complete redaction placeholder is consumed as one unit so a query value redacted before
     * the path runs (e.g. `?access_token=[REDACTED]`) does not leave a trailing bracket behind.
     */
    private const val PATH_TAIL =
        """(?:\[REDACTED(?:_[A-Z0-9]+)?\]|[^\r\n"'<>\]|:()]|\(|\)(?=[^\s"'<>\]|:]))+"""

    private val CONTENT_URI_REGEX = Regex(
        """(?i)\bcontent://$PATH_TAIL"""
    )

    private val ONEDRIVE_GRAPH_PATH_REGEX = Regex(
        """(?i)\b((?:me/)?drive/root:/)(?!\[REDACTED(?:_[A-Z0-9]+)?\])$PATH_TAIL"""
    )

    private const val ANDROID_ABSOLUTE_ROOT =
        """(?:/data/user/\d+|/data/data|/storage/[A-Za-z0-9_-]+|/mnt|/sdcard)/"""

    /**
     * Root without its leading slash, used when a path is glued to preceding text such as
     * `打开/data/user/0/...` or `中文/sdcard/...`. Omits `storage` so spaced OneDrive base paths
     * are still redacted as a whole by the relative-path rule instead of only their suffix.
     */
    private const val ANDROID_PREFIXED_ROOT =
        """(?:data/user/\d+|data/data|mnt|sdcard)/"""

    /**
     * Non-whitespace path segment preceding a slash-prefixed Android root. Full-width CJK
     * punctuation is excluded so diagnostic labels such as `路径：/data/data/...` are preserved.
     */
    private const val ANDROID_LEADING_PATH_SEGMENT =
        "[^\\s/\"'<>()\\[\\]:：，。；、！？（）]+/" // not-ui-text: regex character class, never rendered

    private val ANDROID_PATH_REGEX = Regex(
        """$PATH_LEFT_BOUNDARY(?:$ANDROID_ABSOLUTE_ROOT|(?:$ANDROID_LEADING_PATH_SEGMENT)+$ANDROID_PREFIXED_ROOT)$PATH_TAIL"""
    )

    private const val ONEDRIVE_STORAGE_FOLDER = "storage/"
    private const val ONEDRIVE_PATH_KEY_MAX_LENGTH = 64

    /**
     * Leading diagnostic words kept outside a redacted OneDrive relative path so messages such as
     * `failed Zotero/storage/...` or `failed to read My Library/storage/...` keep their wording.
     */
    private val ONEDRIVE_DIAGNOSTIC_PREFIX_WORDS = setOf(
        "failed", "failure", "error", "warning", "unable", "cannot", "can't", "couldn't",
        "denied", "exception", "while", "when", "trying", "attempt", "attempting", "open",
        "opened", "opening", "read", "reading", "write", "writing", "download", "downloading",
        "upload", "uploading", "delete", "deleting", "resolve", "resolving", "load", "loading",
        "save", "saving", "sync", "syncing", "fetch", "fetching", "request", "requesting",
        "response", "missing", "invalid", "unknown", "unexpected", "not", "found", "to", "for",
        "from", "at", "in", "on", "of", "with", "without", "was", "were", "is", "are", "has",
        "have", "had", "been", "being", "it", "its", "as", "into", "via", "using", "get",
        "getting", "put", "post", "local", "remote", "path", "file", "folder", "directory",
        "uri", "url"
    )

    /**
     * Strips explicit secret values from [raw], replacing each occurrence with [REDACTED].
     * Secrets shorter than 4 characters are ignored to avoid corrupting normal diagnostic text.
     */
    fun strip(raw: String?, vararg secrets: String?): String {
        if (raw.isNullOrEmpty()) return ""
        return stripSecrets(raw, secrets.asList())
    }

    /**
     * Applies both explicit secret stripping and defense-in-depth regex redaction for API keys,
     * OAuth tokens, JWTs, sensitive query parameters, emails, base64 payloads, content:// URIs,
     * local and external storage paths, and OneDrive attachment paths (relative storage paths
     * and Graph `root:/` URLs).
     */
    fun redactText(raw: String?, extraSecrets: Collection<String?> = emptyList()): String {
        if (raw.isNullOrEmpty()) return ""
        var sanitized = stripSecrets(raw, extraSecrets)
        sanitized = DATA_BASE64_REGEX.replace(sanitized, "data:$REDACTED_BASE64")
        // Headers, credentials and key-value secrets run before path redaction: a path token
        // allows spaces, so it could otherwise swallow a following `api_key: value` key name and
        // hide the secret from the key-value rules.
        sanitized = HEADER_LINE_REGEX.replace(sanitized) { match ->
            "${match.groupValues[1]}$REDACTED"
        }
        sanitized = INLINE_HEADER_REGEX.replace(sanitized) { match ->
            val sep = if (match.groupValues[2] == ":") ": " else "="
            "${match.groupValues[1]}$sep$REDACTED"
        }
        sanitized = BEARER_OR_BASIC_REGEX.replace(sanitized) { match ->
            "${match.groupValues[1]} $REDACTED"
        }
        sanitized = JWT_REGEX.replace(sanitized, REDACTED_JWT)
        sanitized = JSON_SECRET_REGEX.replace(sanitized) { match ->
            "${match.groupValues[1]}\"$REDACTED\""
        }
        sanitized = KV_SECRET_REGEX.replace(sanitized) { match ->
            "${match.groupValues[1]}${match.groupValues[2]}$REDACTED"
        }
        sanitized = CONTENT_URI_REGEX.replace(sanitized, REDACTED_PATH)
        sanitized = ONEDRIVE_GRAPH_PATH_REGEX.replace(sanitized) { match ->
            "${match.groupValues[1]}$REDACTED_PATH"
        }
        sanitized = ANDROID_PATH_REGEX.replace(sanitized, REDACTED_PATH)
        sanitized = redactOneDriveRelativePaths(sanitized)
        sanitized = QUERY_PARAM_REGEX.replace(sanitized) { match ->
            "${match.groupValues[1]}$REDACTED"
        }
        sanitized = EMAIL_REGEX.replace(sanitized, REDACTED_EMAIL)
        return sanitized
    }

    fun throwableLabel(t: Throwable?): String = t?.javaClass?.simpleName ?: "Unknown"

    /**
     * Returns a user-safe message: only exceptions explicitly marked with
     * [SafeUserMessageException] may surface their message (still redacted as defense-in-depth);
     * all third-party/platform exceptions map to [fallback].
     */
    fun userFacing(t: Throwable?, fallback: String): String {
        if (t is SafeUserMessageException) {
            val cleaned = redactText(t.message).trim()
            if (cleaned.isNotEmpty()) return cleaned
        }
        return fallback
    }

    /**
     * Redacts OneDrive relative storage paths, including base paths containing spaces such as
     * `My Library/storage/KEY/file.pdf` and `Zotero storage/KEY/file.pdf`. Implemented as a
     * single left-to-right scan rather than a regex: the optional spaced base prefix and the
     * path tail admit many overlapping splits, and a backtracking pattern over long exception
     * messages or crash reports can consume super-linear time.
     */
    private fun redactOneDriveRelativePaths(text: String): String {
        val result = StringBuilder(text.length)
        var cursor = 0
        var searchFrom = 0
        while (true) {
            val storageIndex = indexOfIgnoreCase(text, ONEDRIVE_STORAGE_FOLDER, searchFrom)
            if (storageIndex < 0) break
            val keyStart = storageIndex + ONEDRIVE_STORAGE_FOLDER.length
            var keyEnd = keyStart
            while (keyEnd < text.length &&
                keyEnd - keyStart < ONEDRIVE_PATH_KEY_MAX_LENGTH &&
                isOnedriveKeyChar(text[keyEnd])
            ) {
                keyEnd++
            }
            if (keyEnd == keyStart || keyEnd >= text.length || text[keyEnd] != '/') {
                searchFrom = storageIndex + 1
                continue
            }
            val tailEnd = parsePathTailEnd(text, keyEnd + 1)
            if (tailEnd < 0) {
                searchFrom = storageIndex + 1
                continue
            }
            val matchStart = findOneDriveRelativePathStart(text, storageIndex, cursor)
            if (matchStart < 0) {
                searchFrom = storageIndex + 1
                continue
            }
            result.append(text, cursor, matchStart)
            result.append(REDACTED_PATH)
            cursor = tailEnd
            searchFrom = tailEnd
        }
        if (cursor < text.length) result.append(text, cursor, text.length)
        return result.toString()
    }

    private fun findOneDriveRelativePathStart(
        text: String,
        storageIndex: Int,
        lowerBound: Int
    ): Int {
        var runStart = storageIndex
        while (runStart > lowerBound) {
            val previous = text[runStart - 1]
            if (previous == '/' || isRelaxedPathChar(previous)) {
                runStart--
            } else {
                break
            }
        }
        var start = structuralPathStart(text, runStart, storageIndex)
        if (start < 0) return -1
        while (start < storageIndex) {
            var tokenEnd = start
            while (tokenEnd < storageIndex &&
                text[tokenEnd] != '/' &&
                !isRegexWhitespace(text[tokenEnd])
            ) {
                tokenEnd++
            }
            if (tokenEnd >= storageIndex ||
                !isRegexWhitespace(text[tokenEnd]) ||
                text.substring(start, tokenEnd).lowercase() !in ONEDRIVE_DIAGNOSTIC_PREFIX_WORDS
            ) {
                break
            }
            var next = tokenEnd
            while (next < storageIndex && (text[next] == '/' || isRegexWhitespace(text[next]))) {
                next++
            }
            if (next == storageIndex) {
                if (!isPathLeftBoundary(text, storageIndex)) return -1
                start = storageIndex
                break
            }
            if (!hasValidRelativePathPrefix(text, next, storageIndex)) return -1
            start = next
        }
        if (start < lowerBound || !hasValidRelativePathPrefix(text, start, storageIndex)) {
            return -1
        }
        return start
    }

    private fun structuralPathStart(text: String, runStart: Int, storageIndex: Int): Int {
        var start = runStart
        while (start < storageIndex && (text[start] == '/' || isRegexWhitespace(text[start]))) {
            start++
        }
        if (start == storageIndex) {
            return if (isPathLeftBoundary(text, storageIndex)) storageIndex else -1
        }
        var hasSlash = false
        var hasWhitespace = false
        var lastDoubleSlash = -1
        for (i in start until storageIndex) {
            val c = text[i]
            if (c == '/') {
                hasSlash = true
                if (i > start && text[i - 1] == '/') lastDoubleSlash = i
            } else if (isRegexWhitespace(c)) {
                hasWhitespace = true
            }
        }
        if (!hasSlash) return if (hasWhitespace) start else -1
        if (lastDoubleSlash >= 0) {
            var next = lastDoubleSlash + 1
            while (next < storageIndex && (text[next] == '/' || isRegexWhitespace(text[next]))) {
                next++
            }
            if (next == storageIndex) {
                return if (isPathLeftBoundary(text, storageIndex)) storageIndex else -1
            }
            var nextHasSlash = false
            var nextHasWhitespace = false
            for (i in next until storageIndex) {
                if (text[i] == '/') nextHasSlash = true
                else if (isRegexWhitespace(text[i])) nextHasWhitespace = true
            }
            return if (nextHasSlash || nextHasWhitespace) next else -1
        }
        return if (isPathLeftBoundary(text, start)) start else -1
    }

    private fun hasValidRelativePathPrefix(text: String, start: Int, storageIndex: Int): Boolean {
        if (start == storageIndex) return isPathLeftBoundary(text, storageIndex)
        if (start > storageIndex || !isPathLeftBoundary(text, start)) return false
        if (text[start] == '/' || isRegexWhitespace(text[start])) return false
        var hasSlash = false
        var hasWhitespace = false
        var previousWasSlash = false
        for (i in start until storageIndex) {
            val c = text[i]
            if (c == '/') {
                if (previousWasSlash) return false
                hasSlash = true
                previousWasSlash = true
            } else {
                if (isRegexWhitespace(c)) hasWhitespace = true
                previousWasSlash = false
            }
        }
        return if (hasSlash) true else hasWhitespace
    }

    private fun parsePathTailEnd(text: String, start: Int): Int {
        var i = start
        while (i < text.length) {
            if (text.startsWith("[REDACTED", i)) {
                val bracket = i + 9
                if (bracket < text.length && text[bracket] == ']') {
                    i = bracket + 1
                    continue
                }
                if (bracket < text.length && text[bracket] == '_') {
                    var end = bracket + 1
                    while (end < text.length && (text[end] in 'A'..'Z' || text[end] in '0'..'9')) {
                        end++
                    }
                    if (end > bracket + 1 && end < text.length && text[end] == ']') {
                        i = end + 1
                        continue
                    }
                }
            }
            val c = text[i]
            when {
                c == '(' -> i++
                c == ')' -> {
                    if (i + 1 >= text.length) break
                    val next = text[i + 1]
                    if (isRegexWhitespace(next) || next == '"' || next == '\'' || next == '<' ||
                        next == '>' || next == ']' || next == '|' || next == ':'
                    ) {
                        break
                    }
                    i++
                }
                c == '\r' || c == '\n' || c == '"' || c == '\'' || c == '<' || c == '>' ||
                    c == ']' || c == '|' || c == ':' -> break
                else -> i++
            }
        }
        return if (i > start) i else -1
    }

    private fun indexOfIgnoreCase(text: String, needle: String, startIndex: Int): Int {
        val lastStart = text.length - needle.length
        if (startIndex > lastStart) return -1
        for (i in startIndex..lastStart) {
            if (text.regionMatches(i, needle, 0, needle.length, ignoreCase = true)) return i
        }
        return -1
    }

    private fun isOnedriveKeyChar(c: Char): Boolean =
        c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '_' || c == '-'

    private fun isRelaxedPathChar(c: Char): Boolean = c !in "/\"'<>()[]:\r\n"

    private fun isRegexWhitespace(c: Char): Boolean =
        c == ' ' || c == '\t' || c == '\n' || c == '\u000B' || c == '\u000C' || c == '\r'

    private fun isPathLeftBoundary(text: String, index: Int): Boolean {
        if (index <= 0) return true
        val previous = text[index - 1]
        return !(previous.isLetterOrDigit() || previous == '_' || previous == '.' || previous == '-')
    }

    private fun stripSecrets(raw: String, secrets: Collection<String?>): String {
        var result = raw
        val normalizedSecrets = secrets
            .asSequence()
            .filterNotNull()
            .map { it.trim() }
            .filter { it.length >= 4 }
            .distinct()
            .sortedByDescending { it.length }
            .toList()
        for (secret in normalizedSecrets) {
            if (result.contains(secret)) {
                result = result.replace(secret, REDACTED)
            }
        }
        return result
    }
}
