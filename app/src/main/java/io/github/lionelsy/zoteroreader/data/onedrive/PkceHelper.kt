package io.github.lionelsy.zoteroreader.data.onedrive

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * Cryptographic helper for OAuth 2.0 PKCE (RFC 7636, S256) and CSRF state generation.
 *
 * Uses [java.security.SecureRandom] and [java.util.Base64] (API 26+) so it works identically
 * on Android devices and pure JVM unit tests.
 */
object PkceHelper {

    private const val DEFAULT_VERIFIER_BYTE_LENGTH = 64
    private const val DEFAULT_STATE_BYTE_LENGTH = 32
    private const val MIN_VERIFIER_LENGTH = 43
    private const val MAX_VERIFIER_LENGTH = 128

    private val secureRandom = SecureRandom()
    private val base64UrlEncoder: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()

    data class PkceSession(
        val codeVerifier: String,
        val codeChallenge: String,
        val state: String
    )

    /**
     * Generates a high-entropy RFC 7636 code verifier using URL-safe Base64 without padding.
     */
    fun generateCodeVerifier(byteLength: Int = DEFAULT_VERIFIER_BYTE_LENGTH): String {
        require(byteLength in 32..96) { "PKCE verifier byte length must produce 43..128 chars" }
        val bytes = ByteArray(byteLength)
        secureRandom.nextBytes(bytes)
        return base64UrlEncoder.encodeToString(bytes)
    }

    /**
     * Computes `BASE64URL-ENCODE(SHA256(ASCII(code_verifier)))` per RFC 7636 §4.2.
     */
    fun computeCodeChallengeS256(codeVerifier: String): String {
        require(codeVerifier.length in MIN_VERIFIER_LENGTH..MAX_VERIFIER_LENGTH) {
            "PKCE code verifier length must be between $MIN_VERIFIER_LENGTH and $MAX_VERIFIER_LENGTH"
        }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(codeVerifier.toByteArray(Charsets.US_ASCII))
        return base64UrlEncoder.encodeToString(digest)
    }

    /**
     * Generates a cryptographically random CSRF protection `state` parameter.
     */
    fun generateState(byteLength: Int = DEFAULT_STATE_BYTE_LENGTH): String {
        require(byteLength >= 16) { "CSRF state must have at least 128 bits of entropy" }
        val bytes = ByteArray(byteLength)
        secureRandom.nextBytes(bytes)
        return base64UrlEncoder.encodeToString(bytes)
    }

    /**
     * Creates a fresh PKCE S256 verifier/challenge pair and CSRF state.
     */
    fun createSession(): PkceSession {
        val verifier = generateCodeVerifier()
        val challenge = computeCodeChallengeS256(verifier)
        val state = generateState()
        return PkceSession(
            codeVerifier = verifier,
            codeChallenge = challenge,
            state = state
        )
    }

    /**
     * Constant-time string comparison for CSRF `state` verification.
     */
    fun constantTimeEquals(expected: String?, actual: String?): Boolean {
        if (expected.isNullOrBlank() || actual.isNullOrBlank()) return false
        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            actual.toByteArray(Charsets.UTF_8)
        )
    }
}
