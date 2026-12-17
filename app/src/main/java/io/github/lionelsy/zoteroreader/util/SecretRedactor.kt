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
        """[^\s/"'<>()\[\]:：，。；、！？（）]+/"""

    private val ANDROID_PATH_REGEX = Regex(
        """$PATH_LEFT_BOUNDARY(?:$ANDROID_ABSOLUTE_ROOT|(?:$ANDROID_LEADING_PATH_SEGMENT)+$ANDROID_PREFIXED_ROOT)$PATH_TAIL"""
    )

    private const val RELAXED_PATH_CHAR = """[^/"'<>()\[\]:\r\n]"""
    private const val RELAXED_PATH_SEGMENT = "${RELAXED_PATH_CHAR}+"
    private const val SAFE_PATH_SEGMENT = """[^\s/"'<>()\[\]:]+"""

    /**
     * OneDrive relative storage paths, including base paths containing spaces. A single relaxed
     * slash-terminated segment directly before `storage/` is only accepted with preceding relaxed
     * segments so diagnostics such as `failed Zotero/storage/...` keep their leading text.
     */
    private val ONEDRIVE_RELATIVE_PATH_REGEX = Regex(
        """(?i)$PATH_LEFT_BOUNDARY(?:""" +
            """(?:$RELAXED_PATH_SEGMENT/(?:$RELAXED_PATH_SEGMENT/)+$RELAXED_PATH_CHAR*)""" +
            """|(?:$RELAXED_PATH_SEGMENT/$RELAXED_PATH_CHAR+)""" +
            """|[^\s/"'<>()\[\]:]$RELAXED_PATH_CHAR*\s$RELAXED_PATH_CHAR*""" +
            """|(?:$SAFE_PATH_SEGMENT/)*""" +
            """)storage/[A-Za-z0-9_-]{1,64}/$PATH_TAIL"""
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
        sanitized = ONEDRIVE_RELATIVE_PATH_REGEX.replace(sanitized, REDACTED_PATH)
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
