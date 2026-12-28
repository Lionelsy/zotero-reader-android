package io.github.lionelsy.zoteroreader.data.prefs

import android.content.Context
import android.os.Build
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import org.w3c.dom.Element
import org.xml.sax.SAXException
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import javax.crypto.SecretKey
import javax.xml.parsers.DocumentBuilderFactory

/** Ordinary-preference boolean saying the new container was written and verified. */
internal const val SECRET_STORE_V2_VERIFIED_KEY = "secret_store_v2_verified"

/** Ordinary-preference boolean saying the post-migration legacy cleanup finished completely. */
internal const val SECRET_STORE_LEGACY_CLEANUP_DONE_KEY = "secret_store_v2_legacy_cleanup_done"

private const val ANDROID_KEYSTORE = "AndroidKeyStore"
private const val AES_ALGORITHM = "AES"
private const val LEGACY_KEY_KEYSET_NAME =
    "__androidx_security_crypto_encrypted_prefs_key_keyset__"
private const val LEGACY_VALUE_KEYSET_NAME =
    "__androidx_security_crypto_encrypted_prefs_value_keyset__"
private const val MAX_LEGACY_XML_BYTES = 4 * 1024 * 1024

private val FORBIDDEN_XML_DECLARATION =
    Regex("<!\\s*(?:DOCTYPE|ENTITY)\\b", RegexOption.IGNORE_CASE)
private val XML_ENCODING_DECLARATION =
    Regex("^\\s*<\\?xml[^>]*?encoding\\s*=\\s*[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)

/** Read-only access to the legacy EncryptedSharedPreferences container. */
internal interface LegacySecretContainerReader {
    fun exists(): Boolean

    fun readKnownEntries(): Map<String, SecretEntry>

    /** True when any legacy file or key alias artifact may remain, readable or not. */
    fun artifactsPresent(): Boolean = exists()

    /** True only while the legacy encrypted container can still be read. */
    fun readableArtifactsPresent(): Boolean = artifactsPresent()
}

/** The new Keystore-backed container as a migration target. */
internal interface SecretMigrationTarget {
    fun exists(): Boolean

    fun readAllEntries(): Map<String, SecretEntry>

    fun writeEntriesAtomically(entries: Map<String, SecretEntry>)

    fun deleteNewContainer(): Boolean
}

/** Outcome of a migration attempt; only status, counts and sanitized types. */
internal enum class LegacyMigrationStatus {
    NO_LEGACY,
    MIGRATED,
    ALREADY_MIGRATED,
    LEGACY_CLEANUP_PENDING,
    LEGACY_WIPE_UNFINISHED,
    BLOCKED_BY_PENDING_WIPE,
    LEGACY_CORRUPT,
    TRANSIENT_FAILURE,
    VERIFICATION_FAILED,
    NEW_CONTAINER_CORRUPT
}

/** Sanitized migration result: never a key name, value, path or ciphertext. */
internal data class LegacyMigrationResult(
    val status: LegacyMigrationStatus,
    val migratedEntryCount: Int = 0,
    val legacyCleanup: ContainerDestruction? = null,
    val legacyCleanupPending: Boolean = false,
    val errorType: String? = null,
    val rollbackSucceeded: Boolean = true,
    val verifiedMarkerSet: Boolean = false
)

private fun legacyPrefsFile(context: Context): File {
    val appContext = context.applicationContext ?: context
    return File(
        appContext.applicationInfo.dataDir,
        "shared_prefs/${AppPreferences.SECRET_PREFS_NAME}.xml"
    )
}

private fun legacyBackupFile(context: Context): File =
    File(legacyPrefsFile(context).path + ".bak")

private fun pathExistsNoFollow(file: File): Boolean =
    try {
        Files.readAttributes(
            file.toPath(),
            BasicFileAttributes::class.java,
            LinkOption.NOFOLLOW_LINKS
        )
        true
    } catch (_: NoSuchFileException) {
        false
    } catch (_: Throwable) {
        // Files.exists() reports I/O errors as false; without proof of absence treat the legacy
        // entry as present so unreadable containers are never mistaken for cleared ones.
        true
    }

private fun legacyAliasPresent(context: Context): Boolean = try {
    val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
    keyStore.getKey(MasterKey.DEFAULT_MASTER_KEY_ALIAS, null) != null
} catch (t: Throwable) {
    SafeCrashRecorder.recordNonFatal("encrypted_prefs_master_key_check", t)
    true
}

/** True when the legacy XML or its `.bak` sibling exists, without following symbolic links. */
internal fun hasLegacyContainerFiles(context: Context): Boolean {
    val appContext = context.applicationContext ?: context
    return pathExistsNoFollow(legacyPrefsFile(appContext)) ||
        pathExistsNoFollow(legacyBackupFile(appContext))
}

/**
 * True when the legacy encrypted container could still be read: the main XML or its recoverable
 * `.bak` sibling exists and the legacy master key alias is present. Alias lookup failures are
 * treated conservatively as present.
 */
internal fun legacySecretReadableContainerPresent(context: Context): Boolean {
    val appContext = context.applicationContext ?: context
    if (!hasLegacyContainerFiles(appContext)) return false
    return legacyAliasPresent(appContext)
}

/**
 * The legacy file Android would load: an interrupted SharedPreferences write leaves the newer
 * content in `.bak`, which the framework restores over the main XML when it opens the prefs file.
 */
private fun legacySourceFile(context: Context): File {
    val appContext = context.applicationContext ?: context
    val backup = legacyBackupFile(appContext)
    return if (pathExistsNoFollow(backup)) backup else legacyPrefsFile(appContext)
}

private fun readLegacyXmlSafely(file: File): ByteArray {
    val attributes = try {
        Files.readAttributes(
            file.toPath(),
            BasicFileAttributes::class.java,
            LinkOption.NOFOLLOW_LINKS
        )
    } catch (_: NoSuchFileException) {
        throw IOException("Failed to read legacy secret container")
    } catch (_: IOException) {
        throw IOException("Failed to read legacy secret container")
    }
    if (attributes.isSymbolicLink || !attributes.isRegularFile) {
        throw SecretContainerCorruptedException(
            "Corrupted secret container: legacy container is not a regular file"
        )
    }
    if (attributes.size() > MAX_LEGACY_XML_BYTES.toLong()) {
        throw SecretContainerCorruptedException(
            "Corrupted secret container: legacy container is too large"
        )
    }
    try {
        Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS).use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > MAX_LEGACY_XML_BYTES) {
                    throw SecretContainerCorruptedException(
                        "Corrupted secret container: legacy container is too large"
                    )
                }
                output.write(buffer, 0, read)
            }
            return output.toByteArray()
        }
    } catch (error: SecretContainerCorruptedException) {
        throw error
    } catch (_: IOException) {
        throw IOException("Failed to read legacy secret container")
    }
}

/**
 * Read-only reader of the legacy `EncryptedSharedPreferences` container.
 *
 * It first checks the legacy XML file and its keysets without going through AndroidX/Tink, so a
 * missing or broken keyset is reported as confirmed corruption without opening the old container
 * (which could create or rewrite files). Only then does it reuse the existing legacy master key
 * and read the known keys of [AppPreferences.LEGACY_SECRET_KEYS] one by one; it never calls `getAll`
 * and never writes through the legacy API.
 *
 * The legacy master key alias is checked with a direct `getKey` call instead of a separate
 * alias-existence probe: an alias holding something that is not an AES `SecretKey` is permanently
 * unusable; a missing key (`getKey` returns `null`) is permanently missing on API 31 and later, but
 * only transiently unavailable on API 30 and below, where a failed Keystore query can look like a
 * missing alias; any exception thrown by `getKey` is propagated unchanged.
 */
internal class AndroidLegacySecretContainerReader @JvmOverloads constructor(
    private val context: Context,
    private val sdkInt: Int = SecretFailurePlatform.currentSdkInt()
) : LegacySecretContainerReader {

    override fun exists(): Boolean = hasLegacyContainerFiles(context)

    override fun artifactsPresent(): Boolean = legacySecretArtifactsPresent(context)

    override fun readableArtifactsPresent(): Boolean = legacySecretReadableContainerPresent(context)

    override fun readKnownEntries(): Map<String, SecretEntry> {
        if (!exists()) return emptyMap()
        val bytes = readLegacyXmlSafely(legacySourceFile(context))
        precheckLegacyKeysets(bytes)
        requireLegacyMasterKey(context)
        val prefs = try {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                context,
                AppPreferences.SECRET_PREFS_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (t: Throwable) {
            throw mapLegacyReadError(t, "Corrupted secret container: legacy container cannot be opened")
        }
        val entries = LinkedHashMap<String, SecretEntry>()
        try {
            for (key in AppPreferences.LEGACY_SECRET_KEYS) {
                if (!prefs.contains(key)) continue
                if (key in LONG_SECRET_KEYS) {
                    val value = prefs.getLong(key, 0L)
                    entries[key] = SecretEntry.Number(value)
                } else {
                    val value = prefs.getString(key, null)
                        ?: throw SecretContainerCorruptedException(
                            "Corrupted secret container: legacy entry value is missing"
                        )
                    entries[key] = SecretEntry.Text(value)
                }
            }
        } catch (t: Throwable) {
            throw mapLegacyReadError(t, "Corrupted secret container: legacy entry cannot be read")
        }
        return entries
    }

    private fun requireLegacyMasterKey(context: Context) {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val alias = MasterKey.DEFAULT_MASTER_KEY_ALIAS
        val key = keyStore.getKey(alias, null)
        when {
            key is SecretKey && key.algorithm.equals(AES_ALGORITHM, ignoreCase = true) -> return
            key == null -> {
                if (sdkInt >= 31) {
                    throw SecretKeyPermanentlyUnusableException(SecretFailureMessages.LEGACY_MASTER_KEY_MISSING)
                }
                throw UnrecoverableKeyException(SecretFailureMessages.LEGACY_MASTER_KEY_UNAVAILABLE)
            }
            else -> throw SecretKeyPermanentlyUnusableException(SecretFailureMessages.LEGACY_MASTER_KEY_NOT_AES)
        }
    }

    private fun mapLegacyReadError(error: Throwable, message: String): Throwable {
        if (error is SecretContainerCorruptedException) return error
        val corrupt = SecretFailureClassifier.classify(error) == SecretFailureKind.CONFIRMED_CORRUPT ||
            error is NumberFormatException ||
            error is ClassCastException ||
            error is IllegalArgumentException
        return if (corrupt) {
            SecretContainerCorruptedException(message)
        } else {
            error
        }
    }

    private fun precheckLegacyKeysets(bytes: ByteArray) {
        // Fail closed before DOM parsing: Android's parser rejects some JAXP feature flags, so
        // the scan cannot rely on setFeature succeeding to block DOCTYPE/ENTITY declarations.
        if (containsForbiddenXmlDeclaration(bytes)) throw legacyCorruptedKeysets()
        val decoded = strictDecodeLegacyXml(bytes)
        if (decoded != null && FORBIDDEN_XML_DECLARATION.containsMatchIn(decoded)) {
            throw legacyCorruptedKeysets()
        }
        val document = try {
            val factory = DocumentBuilderFactory.newInstance()
            runCatching {
                factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            }
            runCatching {
                factory.setFeature("http://xml.org/sax/features/external-general-entities", false)
            }
            runCatching {
                factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            }
            runCatching { factory.isExpandEntityReferences = false }
            runCatching { factory.isXIncludeAware = false }
            runCatching {
                factory.setAttribute("http://javax.xml.XMLConstants/property/accessExternalDTD", "")
            }
            runCatching {
                factory.setAttribute("http://javax.xml.XMLConstants/property/accessExternalSchema", "")
            }
            val builder = factory.newDocumentBuilder()
            builder.setEntityResolver(org.xml.sax.EntityResolver { _, _ ->
                throw SAXException("External entities are not allowed")
            })
            builder.parse(ByteArrayInputStream(bytes))
        } catch (_: Throwable) {
            throw legacyCorruptedKeysets()
        }
        val root = document.documentElement ?: throw legacyCorruptedKeysets()
        if (root.tagName != "map") throw legacyCorruptedKeysets()
        val keysets = HashMap<String, String>()
        val children = root.childNodes
        for (index in 0 until children.length) {
            val node = children.item(index)
            if (node !is Element) continue
            if (node.tagName != "string") continue
            val name = node.getAttribute("name")
            if (name != LEGACY_KEY_KEYSET_NAME && name != LEGACY_VALUE_KEYSET_NAME) continue
            keysets[name] = node.textContent.orEmpty()
        }
        val keyKeyset = keysets[LEGACY_KEY_KEYSET_NAME]
        val valueKeyset = keysets[LEGACY_VALUE_KEYSET_NAME]
        if (keyKeyset == null || valueKeyset == null) throw legacyCorruptedKeysets()
        if (!looksStructurallyValidKeyset(keyKeyset) || !looksStructurallyValidKeyset(valueKeyset)) {
            throw legacyCorruptedKeysets()
        }
    }

    private fun containsForbiddenXmlDeclaration(bytes: ByteArray): Boolean {
        if (containsAsciiXmlDeclaration(bytes)) return true
        return containsEncodedXmlDeclaration(bytes, unitBytes = 2, littleEndian = true) ||
            containsEncodedXmlDeclaration(bytes, unitBytes = 2, littleEndian = false) ||
            containsEncodedXmlDeclaration(bytes, unitBytes = 4, littleEndian = true) ||
            containsEncodedXmlDeclaration(bytes, unitBytes = 4, littleEndian = false)
    }

    private fun containsAsciiXmlDeclaration(bytes: ByteArray): Boolean {
        var offset = 0
        while (offset + 1 < bytes.size) {
            if (bytes[offset] == '<'.code.toByte() && bytes[offset + 1] == '!'.code.toByte()) {
                var keywordOffset = offset + 2
                while (keywordOffset < bytes.size && isAsciiWhitespace(bytes[keywordOffset])) {
                    keywordOffset++
                }
                if (matchesAsciiKeyword(bytes, keywordOffset, "DOCTYPE") ||
                    matchesAsciiKeyword(bytes, keywordOffset, "ENTITY")
                ) {
                    return true
                }
            }
            offset++
        }
        return false
    }

    private fun isAsciiWhitespace(byte: Byte): Boolean {
        val value = byte.toInt() and 0xFF
        return value == 0x20 || value == 0x09 || value == 0x0A || value == 0x0D
    }

    private fun matchesAsciiKeyword(bytes: ByteArray, offset: Int, keyword: String): Boolean {
        if (offset < 0 || offset + keyword.length > bytes.size) return false
        for (index in keyword.indices) {
            val value = bytes[offset + index].toInt() and 0xFF
            val actual = if (value in 'a'.code..'z'.code) value - 32 else value
            if (actual != keyword[index].uppercaseChar().code) return false
        }
        return true
    }

    private fun containsEncodedXmlDeclaration(
        bytes: ByteArray,
        unitBytes: Int,
        littleEndian: Boolean
    ): Boolean {
        if (bytes.size < unitBytes * 2) return false
        var offset = 0
        while (offset <= bytes.size - unitBytes * 2) {
            if (readAsciiUnit(bytes, offset, unitBytes, littleEndian) == '<'.code &&
                readAsciiUnit(bytes, offset + unitBytes, unitBytes, littleEndian) == '!'.code
            ) {
                var keywordOffset = offset + unitBytes * 2
                while (keywordOffset + unitBytes <= bytes.size) {
                    val code = readAsciiUnit(bytes, keywordOffset, unitBytes, littleEndian)
                    if (code == ' '.code || code == '\t'.code || code == '\n'.code || code == '\r'.code) {
                        keywordOffset += unitBytes
                    } else {
                        break
                    }
                }
                if (matchesEncodedKeyword(bytes, keywordOffset, unitBytes, littleEndian, "DOCTYPE") ||
                    matchesEncodedKeyword(bytes, keywordOffset, unitBytes, littleEndian, "ENTITY")
                ) {
                    return true
                }
            }
            offset += unitBytes
        }
        return false
    }

    private fun readAsciiUnit(
        bytes: ByteArray,
        offset: Int,
        unitBytes: Int,
        littleEndian: Boolean
    ): Int {
        if (offset < 0 || offset + unitBytes > bytes.size) return -1
        if (littleEndian) {
            for (index in unitBytes - 1 downTo 1) {
                if (bytes[offset + index].toInt() != 0) return -1
            }
            val value = bytes[offset].toInt() and 0xFF
            return if (value in 0..127) value else -1
        }
        for (index in 0 until unitBytes - 1) {
            if (bytes[offset + index].toInt() != 0) return -1
        }
        val value = bytes[offset + unitBytes - 1].toInt() and 0xFF
        return if (value in 0..127) value else -1
    }

    private fun matchesEncodedKeyword(
        bytes: ByteArray,
        offset: Int,
        unitBytes: Int,
        littleEndian: Boolean,
        keyword: String
    ): Boolean {
        for (index in keyword.indices) {
            val unit = readAsciiUnit(bytes, offset + index * unitBytes, unitBytes, littleEndian)
            if (unit < 0) return false
            if (unit.toChar().uppercaseChar().code != keyword[index].uppercaseChar().code) return false
        }
        return true
    }

    private fun strictDecodeLegacyXml(bytes: ByteArray): String? {
        val charset = detectLegacyXmlCharset(bytes) ?: return null
        return try {
            val decoder = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: Throwable) {
            null
        }
    }

    private fun detectLegacyXmlCharset(bytes: ByteArray): Charset? {
        fun hasPrefix(vararg prefix: Int): Boolean =
            bytes.size >= prefix.size &&
                prefix.indices.all { (bytes[it].toInt() and 0xFF) == prefix[it] }

        return when {
            hasPrefix(0xFF, 0xFE, 0x00, 0x00) -> charsetOrNull("UTF-32LE")
            hasPrefix(0x00, 0x00, 0xFE, 0xFF) -> charsetOrNull("UTF-32BE")
            hasPrefix(0xFF, 0xFE) -> charsetOrNull("UTF-16LE")
            hasPrefix(0xFE, 0xFF) -> charsetOrNull("UTF-16BE")
            hasPrefix(0xEF, 0xBB, 0xBF) -> charsetOrNull("UTF-8")
            hasPrefix(0x00, 0x00, 0x00, 0x3C) -> charsetOrNull("UTF-32BE")
            hasPrefix(0x3C, 0x00, 0x00, 0x00) -> charsetOrNull("UTF-32LE")
            hasPrefix(0x00, 0x3C, 0x00, 0x3F) -> charsetOrNull("UTF-16BE")
            hasPrefix(0x3C, 0x00, 0x3F, 0x00) -> charsetOrNull("UTF-16LE")
            else -> {
                val head = String(bytes, 0, minOf(bytes.size, 256), Charsets.ISO_8859_1)
                val declared = XML_ENCODING_DECLARATION.find(head)
                    ?.groupValues
                    ?.getOrNull(1)
                    ?.trim()
                    ?.let { charsetOrNull(it) }
                declared ?: charsetOrNull("UTF-8")
            }
        }
    }

    private fun charsetOrNull(name: String): Charset? =
        try {
            Charset.forName(name)
        } catch (_: Throwable) {
            null
        }

    private fun looksStructurallyValidKeyset(raw: String): Boolean {
        // AndroidX stores Tink's EncryptedKeyset protobuf hex-encoded in SharedPreferences
        // (SharedPrefKeysetWriter.write(EncryptedKeyset) -> Hex.encode; minSdk 26 always uses
        // the encrypted keyset path). Validate that shape instead of plaintext JSON/Base64.
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length % 2 != 0) return false
        val bytes = ByteArray(trimmed.length / 2)
        for (index in bytes.indices) {
            val high = hexDigit(trimmed[index * 2])
            val low = hexDigit(trimmed[index * 2 + 1])
            if (high < 0 || low < 0) return false
            bytes[index] = ((high shl 4) or low).toByte()
        }
        return looksLikeEncryptedKeyset(bytes)
    }

    private fun hexDigit(char: Char): Int = when (char) {
        in '0'..'9' -> char - '0'
        in 'a'..'f' -> char - 'a' + 10
        in 'A'..'F' -> char - 'A' + 10
        else -> -1
    }

    private fun looksLikeEncryptedKeyset(bytes: ByteArray): Boolean {
        val cursor = ProtoCursor(bytes)
        var keysetInfo: ByteArray? = null
        var encryptedKeyset: ByteArray? = null
        while (cursor.hasRemaining()) {
            val tag = cursor.readVarint() ?: return false
            val fieldNumber = tag ushr 3
            val wireType = (tag and 7L).toInt()
            if (fieldNumber == 0L || wireType != 2) return false
            val value = cursor.readLengthDelimited() ?: return false
            when (fieldNumber) {
                2L -> {
                    if (encryptedKeyset != null) return false
                    encryptedKeyset = value
                }
                3L -> {
                    if (keysetInfo != null) return false
                    keysetInfo = value
                }
                else -> return false
            }
        }
        val info = keysetInfo ?: return false
        val encrypted = encryptedKeyset ?: return false
        return encrypted.isNotEmpty() && looksLikeKeysetInfo(info)
    }

    private fun looksLikeKeysetInfo(bytes: ByteArray): Boolean {
        val cursor = ProtoCursor(bytes)
        var hasPrimaryKeyId = false
        var keyCount = 0
        while (cursor.hasRemaining()) {
            val tag = cursor.readVarint() ?: return false
            val fieldNumber = tag ushr 3
            val wireType = (tag and 7L).toInt()
            when {
                fieldNumber == 1L && wireType == 0 -> {
                    if (hasPrimaryKeyId) return false
                    val primaryKeyId = cursor.readVarint() ?: return false
                    if (primaryKeyId <= 0L || primaryKeyId > 0xFFFF_FFFFL) return false
                    hasPrimaryKeyId = true
                }
                fieldNumber == 2L && wireType == 2 -> {
                    val keyInfo = cursor.readLengthDelimited() ?: return false
                    if (!looksLikeKeyInfo(keyInfo)) return false
                    keyCount++
                }
                else -> return false
            }
        }
        return hasPrimaryKeyId && keyCount > 0
    }

    private fun looksLikeKeyInfo(bytes: ByteArray): Boolean {
        val cursor = ProtoCursor(bytes)
        var typeUrl: String? = null
        var keyId: Long? = null
        while (cursor.hasRemaining()) {
            val tag = cursor.readVarint() ?: return false
            val fieldNumber = tag ushr 3
            val wireType = (tag and 7L).toInt()
            when {
                fieldNumber == 1L && wireType == 2 -> {
                    if (typeUrl != null) return false
                    val rawUrl = cursor.readLengthDelimited() ?: return false
                    val decoded = String(rawUrl, Charsets.UTF_8)
                    if (decoded.isBlank()) return false
                    typeUrl = decoded
                }
                fieldNumber == 2L && wireType == 0 -> {
                    cursor.readVarint() ?: return false
                }
                fieldNumber == 3L && wireType == 0 -> {
                    if (keyId != null) return false
                    val value = cursor.readVarint() ?: return false
                    if (value <= 0L || value > 0xFFFF_FFFFL) return false
                    keyId = value
                }
                fieldNumber == 4L && wireType == 0 -> {
                    cursor.readVarint() ?: return false
                }
                else -> return false
            }
        }
        return typeUrl != null && keyId != null
    }

    private class ProtoCursor(private val bytes: ByteArray) {
        private var offset = 0

        fun hasRemaining(): Boolean = offset < bytes.size

        fun readVarint(): Long? {
            var result = 0L
            var shift = 0
            while (shift < 64) {
                if (offset >= bytes.size) return null
                val byte = bytes[offset++].toInt() and 0xFF
                if (shift == 63 && (byte and 0xFE) != 0) return null
                result = result or ((byte and 0x7F).toLong() shl shift)
                if ((byte and 0x80) == 0) return result
                shift += 7
            }
            return null
        }

        fun readLengthDelimited(): ByteArray? {
            val length = readVarint() ?: return null
            if (length < 0L || length > bytes.size - offset) return null
            val start = offset
            offset += length.toInt()
            return bytes.copyOfRange(start, offset)
        }
    }

    private fun legacyCorruptedKeysets(): SecretContainerCorruptedException =
        SecretContainerCorruptedException(
            "Corrupted secret container: legacy keysets are missing or invalid"
        )

    private companion object {
        val LONG_SECRET_KEYS = setOf(
            AppPreferences.SECRET_ONEDRIVE_TOKEN_EXPIRES_AT,
            AppPreferences.SECRET_ONEDRIVE_SIGN_IN_ATTEMPT_AT,
            AppPreferences.SECRET_ONEDRIVE_OAUTH_STATE_CREATED_AT
        )
    }
}

/**
 * Destroys only the legacy EncryptedSharedPreferences container (XML, its `.bak` sibling) and the
 * legacy master key alias. The new container file and the new key alias are never touched.
 */
internal fun destroyLegacySecretContainer(
    context: Context,
    sdkInt: Int = Build.VERSION.SDK_INT
): ContainerDestruction {
    val appContext = context.applicationContext ?: context
    val prefsFile = legacyPrefsFile(appContext)
    val backupFile = legacyBackupFile(appContext)

    try {
        appContext.deleteSharedPreferences(AppPreferences.SECRET_PREFS_NAME)
    } catch (t: Throwable) {
        SafeCrashRecorder.recordNonFatal("encrypted_prefs_container_delete", t)
    }
    // deleteSharedPreferences can return without removing a file recreated by a stale
    // SharedPreferences writer; unlink the entries directly without following links.
    if (pathExistsNoFollow(prefsFile)) runCatching { Files.deleteIfExists(prefsFile.toPath()) }
    if (pathExistsNoFollow(backupFile)) runCatching { Files.deleteIfExists(backupFile.toPath()) }
    val filesGone = !pathExistsNoFollow(prefsFile) && !pathExistsNoFollow(backupFile)
    if (!filesGone) {
        SafeCrashRecorder.recordNonFatal(
            "encrypted_prefs_container_delete",
            IllegalStateException("Encrypted preferences file still present on disk")
        )
    }

    val keyDeleted = try {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        var deleteReturnedNormally = false
        try {
            keyStore.deleteEntry(MasterKey.DEFAULT_MASTER_KEY_ALIAS)
            deleteReturnedNormally = true
        } catch (t: Throwable) {
            SafeCrashRecorder.recordNonFatal("encrypted_prefs_master_key_delete", t)
        }
        val stillPresent: Boolean? = try {
            keyStore.getKey(MasterKey.DEFAULT_MASTER_KEY_ALIAS, null) != null
        } catch (t: Throwable) {
            SafeCrashRecorder.recordNonFatal("encrypted_prefs_master_key_check", t)
            null
        }
        isAliasDeletionProven(deleteReturnedNormally, stillPresent, sdkInt)
    } catch (t: Throwable) {
        SafeCrashRecorder.recordNonFatal("encrypted_prefs_master_key_delete", t)
        false
    }

    return ContainerDestruction(filesGone = filesGone, keyDeleted = keyDeleted)
}

/** True when any legacy container artifact may still be on disk or in the Keystore. */
internal fun legacySecretArtifactsPresent(context: Context): Boolean {
    val appContext = context.applicationContext ?: context
    if (hasLegacyContainerFiles(appContext)) return true
    return legacyAliasPresent(appContext)
}

/**
 * Migration target over the versioned AES-256-GCM container. The master key is loaded/created
 * lazily, so checking or inspecting does not create the new alias; writes seal the whole map with
 * a fresh nonce and replace the file atomically.
 */
internal class KeystoreSecretMigrationTarget @JvmOverloads constructor(
    private val storage: SecretContainerStorage,
    private val keyProvider: SecretKeyProvider,
    private val cipher: GcmCipher = AndroidGcmCipher,
    private val rollbackGuard: SecretRollbackGuard = defaultSecretRollbackGuard(storage)
) : SecretMigrationTarget {

    private val lock = Any()
    private var cachedKey: SecretKey? = null
    private var cachedKeyGeneration: Int? = null

    private fun cachedKeyFor(generation: Int): SecretKey? =
        cachedKey?.takeIf { cachedKeyGeneration == generation }

    private fun rememberKey(generation: Int, key: SecretKey) {
        cachedKey = key
        cachedKeyGeneration = generation
    }

    private fun loadOrCreateKeyForNewTarget(): SecretKey {
        cachedKeyFor(0)?.let { return it }
        return keyProvider.loadOrCreateKey().also { rememberKey(0, it) }
    }

    override fun exists(): Boolean = storage.exists()

    override fun readAllEntries(): Map<String, SecretEntry> = synchronized(lock) {
        val bytes = storage.read()
        if (bytes == null) return@synchronized emptyMap()
        val header = SecretContainerFormat.inspectHeader(bytes)
        if (!header.versioned) {
            throw SecretContainerCorruptedException(
                "Corrupted secret container: unsupported format"
            )
        }
        val existingKey = cachedKeyFor(header.generation) ?: loadExistingKeyForRead(header.generation)
            ?: throw SecretKeyPermanentlyUnusableException(SecretFailureMessages.MASTER_KEY_MISSING)
        val entries = SecretContainerFormat.openVersioned(bytes, existingKey, cipher)
        val floor = rollbackGuard.floor() ?: 0L
        if (header.epoch < floor) {
            throw SecretContainerCorruptedException(
                "Corrupted secret container: replayed container"
            )
        }
        entries
    }

    private fun loadExistingKeyForRead(generation: Int): SecretKey? {
        if (generation != 0) {
            val generationProvider = keyProvider as? GenerationSecretKeyProvider
            if (generationProvider != null) {
                return generationProvider.loadExistingKeyForGeneration(generation)
            }
        }
        return keyProvider.loadExistingKey()
    }

    override fun writeEntriesAtomically(entries: Map<String, SecretEntry>): Unit = synchronized(lock) {
        val existingBytes = storage.read()
        val existingHeader = existingBytes?.let { SecretContainerFormat.inspectHeader(it) }
        val generation: Int
        val key: SecretKey
        if (existingHeader == null) {
            generation = 0
            key = loadOrCreateKeyForNewTarget()
        } else {
            if (!existingHeader.versioned) {
                throw SecretContainerCorruptedException(
                    "Corrupted secret container: unsupported format"
                )
            }
            generation = existingHeader.generation
            key = cachedKeyFor(generation)
                ?: loadExistingKeyForRead(generation)
                ?: throw SecretKeyPermanentlyUnusableException(SecretFailureMessages.MASTER_KEY_MISSING)
        }
        val floor = rollbackGuard.floor() ?: 0L
        val base = maxOf(floor, existingHeader?.epoch ?: 0L)
        if (base >= Long.MAX_VALUE) {
            throw IOException("Secret container write epoch exhausted")
        }
        val epoch = base + 1
        val container = SecretContainerFormat.sealVersioned(
            entries,
            key,
            generation,
            cipher,
            epoch
        )
        storage.writeAtomically(container)
        if (!rollbackGuard.record(epoch)) {
            throw IOException("Secret container write epoch was not recorded")
        }
    }

    override fun deleteNewContainer(): Boolean = synchronized(lock) {
        val deleted = storage.delete()
        if (deleted) {
            cachedKey = null
            cachedKeyGeneration = null
        }
        deleted
    }
}

/**
 * Performs the one-time lossless migration from the legacy container into the new container.
 *
 * Commit protocol for `verified == false`: read known legacy entries (with retries) -> durably
 * record marker=false -> write the whole batch atomically -> read back and compare every entry ->
 * durably record marker=true -> only then destroy the legacy source through the last cleanup
 * record. Verification failure rolls the new target back and never touches the legacy container
 * or the marker. Any failure leaves the legacy container intact for a later launch.
 */
internal class LegacySecretMigration(
    private val legacyReader: LegacySecretContainerReader,
    private val target: SecretMigrationTarget,
    private val destroyLegacyContainer: () -> ContainerDestruction,
    private val legacyWipe: PendingContainerWipe,
    private val legacyCleanup: PendingContainerWipe,
    private val newActiveWipeRecorded: () -> Boolean,
    private val generalStore: GeneralPrefsStore,
    private val delaysMs: List<Long> = SecretInitRetry.DEFAULT_DELAYS_MS,
    private val sleep: (Long) -> Unit = SecretInitRetry::sleepKeepingInterrupt,
    private val onRetry: (Throwable) -> Unit = {},
    private val recordNonFatal: (Throwable) -> Unit = {}
) {

    private data class CleanupOutcome(
        val destruction: ContainerDestruction?,
        val pending: Boolean
    )

    @Synchronized
    fun migrate(): LegacyMigrationResult {
        return try {
            migrateInternal()
        } catch (t: Throwable) {
            report(recordNonFatal, t)
            LegacyMigrationResult(
                status = if (SecretFailureClassifier.classify(t) == SecretFailureKind.CONFIRMED_CORRUPT) {
                    LegacyMigrationStatus.LEGACY_CORRUPT
                } else {
                    LegacyMigrationStatus.TRANSIENT_FAILURE
                },
                errorType = secretErrorTypeName(t),
                verifiedMarkerSet = false
            )
        }
    }

    private fun migrateInternal(): LegacyMigrationResult {
        // 0. An old release's pending-wipe record belongs to the legacy container alone: finish
        // destroying it (never migrate its values) before any new-container work. Once the key
        // is gone the leftover files are unreadable residue, not a legacy container to migrate.
        var legacyWipeFinished = false
        if (legacyWipe.isRecorded) {
            val unfinished = legacyWipe.finishBeforeOpening(destroyLegacyContainer)
            if (unfinished != null) {
                report(recordNonFatal, IOException("Legacy container wipe unfinished"))
                return LegacyMigrationResult(
                    status = LegacyMigrationStatus.LEGACY_WIPE_UNFINISHED,
                    legacyCleanup = unfinished,
                    legacyCleanupPending = true,
                    errorType = null,
                    verifiedMarkerSet = false
                )
            }
            legacyWipeFinished = true
        }

        // 1. A pending wipe of the new active container blocks migration completely.
        if (newActiveWipeRecorded()) {
            return LegacyMigrationResult(status = LegacyMigrationStatus.BLOCKED_BY_PENDING_WIPE)
        }

        // 2. A pending post-migration legacy cleanup is retried before anything else.
        if (legacyCleanup.isRecorded) {
            val unfinished = legacyCleanup.finishBeforeOpening(destroyLegacyContainer)
            if (unfinished != null) {
                report(recordNonFatal, IOException("Legacy container cleanup pending"))
                return LegacyMigrationResult(
                    status = LegacyMigrationStatus.LEGACY_CLEANUP_PENDING,
                    legacyCleanup = unfinished,
                    legacyCleanupPending = true,
                    errorType = null,
                    verifiedMarkerSet = false
                )
            }
        }

        // 3. No legacy container file (main XML or recoverable .bak): nothing to migrate. Any
        // leftover legacy alias or file residue is unreadable and is destroyed through the
        // recorded cleanup path without reading entries. The marker is best-effort for an app
        // that never had one; a failure here does not block opening the new store.
        val legacyExists = if (legacyWipeFinished) {
            false
        } else {
            try {
                legacyReader.exists()
            } catch (t: Throwable) {
                report(recordNonFatal, t)
                return LegacyMigrationResult(
                    status = if (SecretFailureClassifier.classify(t) == SecretFailureKind.CONFIRMED_CORRUPT) {
                        LegacyMigrationStatus.LEGACY_CORRUPT
                    } else {
                        LegacyMigrationStatus.TRANSIENT_FAILURE
                    },
                    errorType = secretErrorTypeName(t),
                    verifiedMarkerSet = false
                )
            }
        }
        if (!legacyExists) {
            val artifactsPresent = try {
                legacyReader.artifactsPresent()
            } catch (t: Throwable) {
                report(recordNonFatal, t)
                return LegacyMigrationResult(
                    status = LegacyMigrationStatus.TRANSIENT_FAILURE,
                    errorType = secretErrorTypeName(t),
                    verifiedMarkerSet = false
                )
            }
            val cleanup = if (artifactsPresent) runLegacyCleanupRecorded() else null
            return when (val marker = readMarker()) {
                is MarkerRead.Failed -> LegacyMigrationResult(
                    status = LegacyMigrationStatus.TRANSIENT_FAILURE,
                    legacyCleanup = cleanup?.destruction,
                    legacyCleanupPending = cleanup?.pending ?: false,
                    errorType = secretErrorTypeName(marker.error),
                    verifiedMarkerSet = false
                )
                is MarkerRead.Value -> {
                    val markerAlreadySet = marker.verified
                    val markerSet = if (markerAlreadySet) true else writeMarker(true)
                    if (!artifactsPresent) markLegacyCleanupDoneIfAbsent()
                    LegacyMigrationResult(
                        status = LegacyMigrationStatus.NO_LEGACY,
                        migratedEntryCount = 0,
                        legacyCleanup = cleanup?.destruction,
                        legacyCleanupPending = cleanup?.pending ?: false,
                        verifiedMarkerSet = markerSet
                    )
                }
            }
        }

        // 4. Decide between the committed new container and a fresh migration. A marker that
        // cannot be read is treated as a transient failure: guessing "unverified" would let old
        // values overwrite the committed new container.
        val marker = when (val read = readMarker()) {
            is MarkerRead.Failed -> return LegacyMigrationResult(
                status = LegacyMigrationStatus.TRANSIENT_FAILURE,
                errorType = secretErrorTypeName(read.error),
                verifiedMarkerSet = false
            )
            is MarkerRead.Value -> read
        }
        val targetExists = try {
            target.exists()
        } catch (t: Throwable) {
            report(recordNonFatal, t)
            return LegacyMigrationResult(
                status = LegacyMigrationStatus.TRANSIENT_FAILURE,
                errorType = secretErrorTypeName(t),
                verifiedMarkerSet = false
            )
        }

        if (marker.verified) {
            return handleVerifiedExisting(targetExists)
        }
        return handleUnverifiedMigration(targetExists)
    }

    private fun handleVerifiedExisting(targetExists: Boolean): LegacyMigrationResult {
        var targetEntries: Map<String, SecretEntry> = emptyMap()
        if (targetExists) {
            try {
                targetEntries = SecretInitRetry.run(
                    delaysMs = delaysMs,
                    sleep = sleep,
                    onRetry = { report(onRetry, it) }
                ) {
                    target.readAllEntries()
                }
            } catch (t: Throwable) {
                report(recordNonFatal, t)
                val status = if (SecretFailureClassifier.classify(t) == SecretFailureKind.CONFIRMED_CORRUPT) {
                    LegacyMigrationStatus.NEW_CONTAINER_CORRUPT
                } else {
                    LegacyMigrationStatus.TRANSIENT_FAILURE
                }
                return LegacyMigrationResult(
                    status = status,
                    errorType = secretErrorTypeName(t),
                    verifiedMarkerSet = false
                )
            }
        }

        if (readLegacyCleanupDone()) {
            val legacyReadable = try {
                legacyReader.readableArtifactsPresent()
            } catch (t: Throwable) {
                report(recordNonFatal, t)
                return LegacyMigrationResult(
                    status = LegacyMigrationStatus.TRANSIENT_FAILURE,
                    errorType = secretErrorTypeName(t),
                    verifiedMarkerSet = true
                )
            }
            if (legacyReadable) {
                return mergeReappearedLegacy(targetEntries)
            }
        }

        // The committed new container is authoritative (even when empty or missing): old values
        // are never read back into it. Only a recorded cleanup of the old source is done.
        val cleanup = runLegacyCleanupRecorded()
        return LegacyMigrationResult(
            status = LegacyMigrationStatus.ALREADY_MIGRATED,
            migratedEntryCount = 0,
            legacyCleanup = cleanup.destruction,
            legacyCleanupPending = cleanup.pending,
            verifiedMarkerSet = true
        )
    }

    /**
     * A legacy container that is readable again after the post-migration cleanup completed was
     * written by an older release after a downgrade (its legacy alias had been destroyed with the
     * migration). Merge those entries into the verified new container instead of deleting them.
     */
    private fun mergeReappearedLegacy(
        targetEntries: Map<String, SecretEntry>
    ): LegacyMigrationResult {
        val legacyEntries = try {
            SecretInitRetry.run(
                delaysMs = delaysMs,
                sleep = sleep,
                onRetry = { report(onRetry, it) }
            ) {
                legacyReader.readKnownEntries()
            }
        } catch (t: Throwable) {
            if (SecretFailureClassifier.classify(t) == SecretFailureKind.CONFIRMED_CORRUPT) {
                report(recordNonFatal, t)
                val cleanup = runLegacyCleanupRecorded()
                return LegacyMigrationResult(
                    status = LegacyMigrationStatus.LEGACY_CORRUPT,
                    migratedEntryCount = 0,
                    legacyCleanup = cleanup.destruction,
                    legacyCleanupPending = cleanup.pending,
                    errorType = secretErrorTypeName(t),
                    verifiedMarkerSet = true
                )
            }
            report(recordNonFatal, t)
            return LegacyMigrationResult(
                status = LegacyMigrationStatus.TRANSIENT_FAILURE,
                errorType = secretErrorTypeName(t),
                verifiedMarkerSet = true
            )
        }

        val merged = LinkedHashMap<String, SecretEntry>(targetEntries)
        var changed = false
        for ((key, entry) in legacyEntries) {
            if (merged[key] != entry) {
                merged[key] = entry
                changed = true
            }
        }
        if (changed) {
            try {
                SecretInitRetry.run(
                    delaysMs = delaysMs,
                    sleep = sleep,
                    onRetry = { report(onRetry, it) }
                ) {
                    target.writeEntriesAtomically(merged)
                }
            } catch (t: Throwable) {
                report(recordNonFatal, t)
                val status = if (SecretFailureClassifier.classify(t) == SecretFailureKind.CONFIRMED_CORRUPT) {
                    LegacyMigrationStatus.NEW_CONTAINER_CORRUPT
                } else {
                    LegacyMigrationStatus.TRANSIENT_FAILURE
                }
                return LegacyMigrationResult(
                    status = status,
                    errorType = secretErrorTypeName(t),
                    verifiedMarkerSet = true
                )
            }
            val readback = try {
                SecretInitRetry.run(
                    delaysMs = delaysMs,
                    sleep = sleep,
                    onRetry = { report(onRetry, it) }
                ) {
                    target.readAllEntries()
                }
            } catch (t: Throwable) {
                report(recordNonFatal, t)
                val status = if (SecretFailureClassifier.classify(t) == SecretFailureKind.CONFIRMED_CORRUPT) {
                    LegacyMigrationStatus.NEW_CONTAINER_CORRUPT
                } else {
                    LegacyMigrationStatus.TRANSIENT_FAILURE
                }
                return LegacyMigrationResult(
                    status = status,
                    errorType = secretErrorTypeName(t),
                    verifiedMarkerSet = true
                )
            }
            if (readback != merged) {
                report(recordNonFatal, IllegalStateException("Secret migration readback mismatch"))
                return LegacyMigrationResult(
                    status = LegacyMigrationStatus.VERIFICATION_FAILED,
                    verifiedMarkerSet = true
                )
            }
        }
        val cleanup = runLegacyCleanupRecorded()
        return LegacyMigrationResult(
            status = if (changed) LegacyMigrationStatus.MIGRATED else LegacyMigrationStatus.ALREADY_MIGRATED,
            migratedEntryCount = legacyEntries.size,
            legacyCleanup = cleanup.destruction,
            legacyCleanupPending = cleanup.pending,
            verifiedMarkerSet = true
        )
    }

    private fun handleUnverifiedMigration(targetExists: Boolean): LegacyMigrationResult {
        val entries = try {
            SecretInitRetry.run(
                delaysMs = delaysMs,
                sleep = sleep,
                onRetry = { report(onRetry, it) }
            ) {
                legacyReader.readKnownEntries()
            }
        } catch (t: Throwable) {
            if (SecretFailureClassifier.classify(t) == SecretFailureKind.CONFIRMED_CORRUPT) {
                // Confirmed corruption: no retry, destroy the old container through the recorded
                // cleanup path, never write the new target and never touch existing new values.
                report(recordNonFatal, t)
                val cleanup = runLegacyCleanupRecorded()
                return LegacyMigrationResult(
                    status = LegacyMigrationStatus.LEGACY_CORRUPT,
                    migratedEntryCount = 0,
                    legacyCleanup = cleanup.destruction,
                    legacyCleanupPending = cleanup.pending,
                    errorType = secretErrorTypeName(t),
                    verifiedMarkerSet = false
                )
            }
            report(recordNonFatal, t)
            return LegacyMigrationResult(
                status = LegacyMigrationStatus.TRANSIENT_FAILURE,
                errorType = secretErrorTypeName(t),
                verifiedMarkerSet = false
            )
        }

        if (entries.isEmpty()) {
            if (targetExists) {
                try {
                    SecretInitRetry.run(
                        delaysMs = delaysMs,
                        sleep = sleep,
                        onRetry = { report(onRetry, it) }
                    ) {
                        target.readAllEntries()
                    }
                } catch (t: Throwable) {
                    report(recordNonFatal, t)
                    val status = if (SecretFailureClassifier.classify(t) == SecretFailureKind.CONFIRMED_CORRUPT) {
                        LegacyMigrationStatus.NEW_CONTAINER_CORRUPT
                    } else {
                        LegacyMigrationStatus.TRANSIENT_FAILURE
                    }
                    return LegacyMigrationResult(
                        status = status,
                        errorType = secretErrorTypeName(t),
                        verifiedMarkerSet = false
                    )
                }
            }
            if (!writeMarker(false)) {
                report(recordNonFatal, IOException("Secret migration marker could not be written"))
                return LegacyMigrationResult(
                    status = LegacyMigrationStatus.TRANSIENT_FAILURE,
                    verifiedMarkerSet = false
                )
            }
            if (!writeMarker(true)) {
                report(recordNonFatal, IOException("Secret migration marker could not be committed"))
                return LegacyMigrationResult(
                    status = LegacyMigrationStatus.TRANSIENT_FAILURE,
                    verifiedMarkerSet = false
                )
            }
            val cleanup = runLegacyCleanupRecorded()
            return LegacyMigrationResult(
                status = LegacyMigrationStatus.MIGRATED,
                migratedEntryCount = 0,
                legacyCleanup = cleanup.destruction,
                legacyCleanupPending = cleanup.pending,
                verifiedMarkerSet = true
            )
        }

        // Marker must be durably false before the target is touched.
        if (!writeMarker(false)) {
            report(recordNonFatal, IOException("Secret migration marker could not be cleared"))
            return LegacyMigrationResult(
                status = LegacyMigrationStatus.TRANSIENT_FAILURE,
                verifiedMarkerSet = false
            )
        }

        // Write the whole batch atomically (a fresh nonce for the whole map).
        fun attemptWrite(): Throwable? = try {
            SecretInitRetry.run(
                delaysMs = delaysMs,
                sleep = sleep,
                onRetry = { report(onRetry, it) }
            ) {
                target.writeEntriesAtomically(entries)
            }
            null
        } catch (t: Throwable) {
            t
        }

        val writeError = attemptWrite()
        if (writeError != null) {
            report(recordNonFatal, writeError)
            val corruptExistingTarget = targetExists &&
                SecretFailureClassifier.classify(writeError) == SecretFailureKind.CONFIRMED_CORRUPT
            if (corruptExistingTarget) {
                // Existing target is corrupt or its generation key is gone; legacy is still the
                // only complete copy. Deleting the damaged target and rebuilding as a fresh gen-0
                // target is lossless.
                val deleted = rollbackNewContainer()
                if (!deleted) {
                    return LegacyMigrationResult(
                        status = LegacyMigrationStatus.NEW_CONTAINER_CORRUPT,
                        errorType = secretErrorTypeName(writeError),
                        rollbackSucceeded = false,
                        verifiedMarkerSet = false
                    )
                }
                val retryError = attemptWrite()
                if (retryError != null) {
                    report(recordNonFatal, retryError)
                    val status = if (SecretFailureClassifier.classify(retryError) == SecretFailureKind.CONFIRMED_CORRUPT) {
                        LegacyMigrationStatus.NEW_CONTAINER_CORRUPT
                    } else {
                        LegacyMigrationStatus.TRANSIENT_FAILURE
                    }
                    // The damaged target has been deleted (the rollback is complete); legacy
                    // stays and the marker stays false so the next launch retries.
                    return LegacyMigrationResult(
                        status = status,
                        errorType = secretErrorTypeName(retryError),
                        rollbackSucceeded = true,
                        verifiedMarkerSet = false
                    )
                }
            } else {
                val rollback = if (!targetExists) rollbackNewContainer() else true
                val status = if (SecretFailureClassifier.classify(writeError) == SecretFailureKind.CONFIRMED_CORRUPT) {
                    LegacyMigrationStatus.NEW_CONTAINER_CORRUPT
                } else {
                    LegacyMigrationStatus.TRANSIENT_FAILURE
                }
                return LegacyMigrationResult(
                    status = status,
                    errorType = secretErrorTypeName(writeError),
                    rollbackSucceeded = rollback,
                    verifiedMarkerSet = false
                )
            }
        }

        // Independent readback and exact per-entry comparison.
        val readback = try {
            SecretInitRetry.run(
                delaysMs = delaysMs,
                sleep = sleep,
                onRetry = { report(onRetry, it) }
            ) {
                target.readAllEntries()
            }
        } catch (t: Throwable) {
            report(recordNonFatal, t)
            val rollback = rollbackNewContainer()
            return LegacyMigrationResult(
                status = LegacyMigrationStatus.VERIFICATION_FAILED,
                errorType = secretErrorTypeName(t),
                rollbackSucceeded = rollback,
                verifiedMarkerSet = false
            )
        }
        if (readback != entries) {
            report(recordNonFatal, IllegalStateException("Secret migration readback mismatch"))
            val rollback = rollbackNewContainer()
            return LegacyMigrationResult(
                status = LegacyMigrationStatus.VERIFICATION_FAILED,
                rollbackSucceeded = rollback,
                verifiedMarkerSet = false
            )
        }

        // Only after a verified readback may the marker commit, which in turn is the only thing
        // that allows the legacy source to be deleted.
        if (!writeMarker(true)) {
            report(recordNonFatal, IOException("Secret migration marker could not be committed"))
            val rollback = rollbackNewContainer()
            return LegacyMigrationResult(
                status = LegacyMigrationStatus.TRANSIENT_FAILURE,
                rollbackSucceeded = rollback,
                verifiedMarkerSet = false
            )
        }

        val cleanup = runLegacyCleanupRecorded()
        return LegacyMigrationResult(
            status = LegacyMigrationStatus.MIGRATED,
            migratedEntryCount = entries.size,
            legacyCleanup = cleanup.destruction,
            legacyCleanupPending = cleanup.pending,
            verifiedMarkerSet = true
        )
    }

    private fun rollbackNewContainer(): Boolean {
        return try {
            target.deleteNewContainer()
        } catch (t: Throwable) {
            report(recordNonFatal, t)
            false
        }
    }

    private fun runLegacyCleanupRecorded(): CleanupOutcome {
        var last: ContainerDestruction? = null
        try {
            SecretInitRetry.run(
                delaysMs = delaysMs,
                sleep = sleep,
                onRetry = { report(onRetry, it) }
            ) {
                val outcome = try {
                    legacyCleanup.recorded(destroyLegacyContainer)
                } catch (t: Throwable) {
                    last = ContainerDestruction(
                        filesGone = false,
                        keyDeleted = false,
                        record = WipeRecord.UNRECORDED
                    )
                    throw t
                }
                last = outcome
                if (!outcome.finished) {
                    throw IOException("Legacy secret container cleanup incomplete")
                }
            }
        } catch (t: Throwable) {
            if (SecretFailureClassifier.classify(t) != SecretFailureKind.CONFIRMED_CORRUPT) {
                report(recordNonFatal, t)
            }
        }
        val outcome = last
        val pending = outcome == null || !outcome.finished
        if (!pending) markLegacyCleanupDoneIfAbsent()
        return CleanupOutcome(
            destruction = outcome,
            pending = pending
        )
    }

    private fun markLegacyCleanupDoneIfAbsent() {
        val artifactsPresent = try {
            legacyReader.artifactsPresent()
        } catch (t: Throwable) {
            report(recordNonFatal, t)
            true
        }
        if (artifactsPresent) return
        try {
            if (!generalStore.putBooleanDurable(SECRET_STORE_LEGACY_CLEANUP_DONE_KEY, true)) {
                report(
                    recordNonFatal,
                    IOException("Legacy cleanup completion marker could not be written")
                )
            }
        } catch (t: Throwable) {
            report(recordNonFatal, t)
        }
    }

    private fun readLegacyCleanupDone(): Boolean =
        try {
            generalStore.getBoolean(SECRET_STORE_LEGACY_CLEANUP_DONE_KEY, false)
        } catch (t: Throwable) {
            report(recordNonFatal, t)
            false
        }

    private sealed interface MarkerRead {
        data class Value(val verified: Boolean) : MarkerRead
        data class Failed(val error: Throwable) : MarkerRead
    }

    private fun readMarker(): MarkerRead {
        return try {
            MarkerRead.Value(generalStore.getBoolean(SECRET_STORE_V2_VERIFIED_KEY, false))
        } catch (t: Throwable) {
            report(recordNonFatal, t)
            MarkerRead.Failed(t)
        }
    }

    private fun writeMarker(value: Boolean): Boolean {
        return try {
            generalStore.putBooleanDurable(SECRET_STORE_V2_VERIFIED_KEY, value)
        } catch (t: Throwable) {
            report(recordNonFatal, t)
            false
        }
    }

    private fun report(callback: (Throwable) -> Unit, error: Throwable) {
        runCatching { callback(sanitizedError(error)) }
    }

    private fun sanitizedError(error: Throwable): Throwable =
        IllegalStateException(
            "Secret migration failed (${secretErrorTypeName(error)})"
        )
}

/**
 * Cleanup hook for the legacy source container, driven by user clear-all and sign-out actions.
 * It writes [PendingContainerWipe.LEGACY_CLEANUP_KEY] before each destruction attempt and reports
 * a readable residual instead of pretending success; it never touches the other wipe records.
 */
internal class LegacySecretCleanupCoordinator(
    private val generalStore: GeneralPrefsStore,
    private val destroyLegacyContainer: () -> ContainerDestruction,
    private val legacyArtifactsPresent: () -> Boolean,
    private val delaysMs: List<Long> = SecretInitRetry.DEFAULT_DELAYS_MS,
    private val sleep: (Long) -> Unit = SecretInitRetry::sleepKeepingInterrupt,
    private val onRetry: (Throwable) -> Unit = {},
    private val legacyReadableContainerPresent: () -> Boolean = legacyArtifactsPresent
) : LegacySecretCleanupHook {

    private val cleanupWipe = PendingContainerWipe(
        generalStore = generalStore,
        delaysMs = delaysMs,
        sleep = sleep,
        onRetry = onRetry,
        recordKey = PendingContainerWipe.LEGACY_CLEANUP_KEY
    )

    override fun retryForUserAction(): LegacyCleanupAttempt {
        val artifactsPresent = legacyArtifactsPresent()
        if (!cleanupWipe.isRecorded && !artifactsPresent) {
            return LegacyCleanupAttempt(
                attempted = false,
                outcome = null,
                residualReadable = false,
                retryRecorded = true,
                destroyedReadableContainer = false
            )
        }
        val readableBefore = try {
            legacyReadableContainerPresent()
        } catch (_: Throwable) {
            // Unknown readability is treated conservatively as a readable container.
            true
        }
        var last: ContainerDestruction? = null
        runCatching {
            SecretInitRetry.run(
                delaysMs = delaysMs,
                sleep = sleep,
                onRetry = onRetry
            ) {
                val outcome = try {
                    cleanupWipe.recorded(destroyLegacyContainer)
                } catch (t: Throwable) {
                    last = ContainerDestruction(
                        filesGone = false,
                        keyDeleted = false,
                        record = WipeRecord.UNRECORDED
                    )
                    throw t
                }
                last = outcome
                if (!outcome.finished) {
                    throw IOException("Legacy secret container cleanup incomplete")
                }
            }
        }
        val outcome = last
        val residualReadable = outcome?.let { !it.secretsGone } ?: true
        return LegacyCleanupAttempt(
            attempted = true,
            outcome = outcome,
            residualReadable = residualReadable,
            retryRecorded = outcome?.record != WipeRecord.UNRECORDED,
            destroyedReadableContainer = readableBefore && outcome?.secretsGone == true
        )
    }
}

/**
 * Production wiring for the migration step. The launch order is:
 * 1. finish a recorded legacy wipe (`PendingContainerWipe.KEY`) with the legacy destroyer;
 * 2. finish a recorded new-container wipe (`NEW_CONTAINER_WIPE_KEY`) with the new destroyer;
 * 3. run [LegacySecretMigration.migrate] (which performs the read/write/verify/cleanup protocol);
 * 4. open the new store and attach [LegacySecretCleanupCoordinator] as its cleanup hook.
 */
internal fun openProductionSecretMigration(
    context: Context,
    generalStore: GeneralPrefsStore,
    delaysMs: List<Long> = SecretInitRetry.DEFAULT_DELAYS_MS,
    sleep: (Long) -> Unit = SecretInitRetry::sleepKeepingInterrupt,
    onRetry: (Throwable) -> Unit = {},
    recordNonFatal: (Throwable) -> Unit = {}
): LegacySecretMigration {
    val appContext = context.applicationContext ?: context
    return LegacySecretMigration(
        legacyReader = AndroidLegacySecretContainerReader(appContext),
        target = KeystoreSecretMigrationTarget(
            storage = AtomicFileContainerStorage(newSecretContainerFile(appContext.noBackupFilesDir)),
            keyProvider = AndroidKeystoreSecretKeyProvider(appContext, NEW_SECRET_KEY_ALIAS),
            cipher = AndroidGcmCipher,
            rollbackGuard = SharedPrefsSecretRollbackGuard(appContext)
        ),
        destroyLegacyContainer = { destroyLegacySecretContainer(appContext) },
        legacyWipe = PendingContainerWipe(
            generalStore = generalStore,
            delaysMs = delaysMs,
            sleep = sleep,
            onRetry = onRetry,
            recordKey = PendingContainerWipe.KEY
        ),
        legacyCleanup = PendingContainerWipe(
            generalStore = generalStore,
            delaysMs = delaysMs,
            sleep = sleep,
            onRetry = onRetry,
            recordKey = PendingContainerWipe.LEGACY_CLEANUP_KEY
        ),
        newActiveWipeRecorded = {
            generalStore.getBoolean(PendingContainerWipe.NEW_CONTAINER_WIPE_KEY, false)
        },
        generalStore = generalStore,
        delaysMs = delaysMs,
        sleep = sleep,
        onRetry = onRetry,
        recordNonFatal = recordNonFatal
    )
}
