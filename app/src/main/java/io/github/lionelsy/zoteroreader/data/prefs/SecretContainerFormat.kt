package io.github.lionelsy.zoteroreader.data.prefs

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Raised when a secret container cannot be parsed or authenticated by its format layer.
 *
 * The message is always a fixed description and never contains a key name, a value, plaintext or
 * ciphertext bytes. [SecretFailureClassifier] treats this type as confirmed corruption: the
 * container cannot become readable on a retry.
 */
internal class SecretContainerCorruptedException(
    message: String,
    cause: Throwable? = null
) : IOException(message, cause)

/** One typed value stored inside the encrypted secret container. */
internal sealed interface SecretEntry {
    data class Text(val value: String) : SecretEntry
    data class Number(val value: Long) : SecretEntry
}

/** Output of [GcmCipher.seal]: the fresh nonce and the authenticated ciphertext (tag included). */
internal data class SealedPayload(
    val nonce: ByteArray,
    val ciphertext: ByteArray
)

/**
 * AEAD seam used by [SecretContainerFormat]. Production always uses [AndroidGcmCipher]; tests
 * inject a deterministic implementation or the real one with JVM AES keys.
 */
internal interface GcmCipher {
    fun seal(key: SecretKey, aad: ByteArray, plaintext: ByteArray): SealedPayload

    fun open(key: SecretKey, nonce: ByteArray, aad: ByteArray, ciphertext: ByteArray): ByteArray
}

/**
 * Platform AES-256-GCM cipher.
 *
 * For encryption the IV is deliberately never supplied by the caller: `Cipher.init` receives
 * only the key and the platform/provider generates a fresh random IV, returned by [Cipher.getIV].
 * That is also what an Android Keystore key created with randomized encryption required needs.
 * The generated 12-byte nonce is stored in the container header and handed back to
 * [GCMParameterSpec] on decryption. Authentication failures ([javax.crypto.AEADBadTagException])
 * propagate unchanged so the failure classifier can recognise them.
 */
internal object AndroidGcmCipher : GcmCipher {
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val EXPECTED_NONCE_BYTES = 12
    private const val TAG_BITS = 128

    override fun seal(key: SecretKey, aad: ByteArray, plaintext: ByteArray): SealedPayload {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        // Never pass GCMParameterSpec/IV here: with randomized encryption required on an Android
        // Keystore key a caller-provided IV is rejected, and the provider must choose the nonce.
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val nonce = cipher.iv
            ?: throw IllegalStateException("AES-GCM cipher did not provide an IV")
        if (nonce.size != EXPECTED_NONCE_BYTES) {
            throw IllegalStateException("AES-GCM cipher provided an unexpected IV length")
        }
        cipher.updateAAD(aad)
        val ciphertext = cipher.doFinal(plaintext)
        return SealedPayload(nonce = nonce, ciphertext = ciphertext)
    }

    override fun open(
        key: SecretKey,
        nonce: ByteArray,
        aad: ByteArray,
        ciphertext: ByteArray
    ): ByteArray {
        if (nonce.size != EXPECTED_NONCE_BYTES) {
            throw SecretContainerCorruptedException("Corrupted secret container: invalid nonce length")
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, nonce))
        cipher.updateAAD(aad)
        return cipher.doFinal(ciphertext)
    }
}

/**
 * Versioned encrypted container format for the new secret store.
 *
 * Binary layout:
 * ```
 * header:  MAGIC ("ZRSC", 4 bytes) | FORMAT_VERSION (1 byte, 1) | NONCE (12 bytes)
 * body:    AES-256-GCM ciphertext of the payload, including the 16-byte tag
 * ```
 * The AAD binds the protocol domain, the magic and the container version. The encrypted payload
 * is `PAYLOAD_VERSION (1) | entry count (4) | entries`, each entry being
 * `keyLen (4) | key UTF-8 | type (1) | string: valueLen (4) + value UTF-8 / long: 8 bytes`,
 * ordered by the UTF-8 bytes of the key. Every key name and value lives inside the ciphertext;
 * the clear header only carries magic, format version and nonce.
 */
internal object SecretContainerFormat {
    private const val MAGIC = "ZRSC"
    private const val FORMAT_VERSION: Byte = 1
    private const val HEADER_SIZE = 17
    private const val NONCE_OFFSET = 5
    private const val NONCE_SIZE = 12
    private const val TAG_SIZE = 16
    private const val MAX_CONTAINER_BYTES = 4 * 1024 * 1024
    private const val PAYLOAD_VERSION: Byte = 1
    private const val TYPE_STRING: Byte = 1
    private const val TYPE_LONG: Byte = 2
    private const val AAD_DOMAIN = "io.github.lionelsy.zoteroreader.secret_container"
    private const val MAX_KEY_BYTES = 4096
    private const val MAX_VALUE_BYTES = 4 * 1024 * 1024
    private const val MIN_ENTRY_BYTES = 10L

    private val MAGIC_BYTES = MAGIC.toByteArray(Charsets.US_ASCII)
    private val CANONICAL_AAD: ByteArray =
        AAD_DOMAIN.toByteArray(Charsets.UTF_8) + MAGIC_BYTES + byteArrayOf(FORMAT_VERSION)

    fun seal(
        entries: Map<String, SecretEntry>,
        key: SecretKey,
        cipher: GcmCipher = AndroidGcmCipher
    ): ByteArray {
        val payload = encodePayload(entries)
        val sealed = cipher.seal(key, CANONICAL_AAD, payload)
        if (sealed.nonce.size != NONCE_SIZE) {
            throw IllegalStateException("AES-GCM cipher returned an unexpected nonce length")
        }
        val output = ByteArrayOutputStream(HEADER_SIZE + sealed.ciphertext.size)
        output.write(MAGIC_BYTES)
        output.write(FORMAT_VERSION.toInt())
        output.write(sealed.nonce)
        output.write(sealed.ciphertext)
        return output.toByteArray()
    }

    fun open(
        container: ByteArray,
        key: SecretKey,
        cipher: GcmCipher = AndroidGcmCipher
    ): Map<String, SecretEntry> {
        if (container.size < HEADER_SIZE + TAG_SIZE) {
            throw corrupted("container is too short")
        }
        if (container.size > MAX_CONTAINER_BYTES) {
            throw corrupted("container is too large")
        }
        if (!hasMagic(container)) {
            throw corrupted("bad magic")
        }
        if (container[4] != FORMAT_VERSION) {
            throw corrupted("unsupported format version")
        }
        val nonce = container.copyOfRange(NONCE_OFFSET, NONCE_OFFSET + NONCE_SIZE)
        val ciphertext = container.copyOfRange(HEADER_SIZE, container.size)
        val plaintext = cipher.open(key, nonce, CANONICAL_AAD, ciphertext)
        return decodePayload(plaintext)
    }

    private fun hasMagic(container: ByteArray): Boolean {
        if (container.size < MAGIC_BYTES.size) return false
        for (index in MAGIC_BYTES.indices) {
            if (container[index] != MAGIC_BYTES[index]) return false
        }
        return true
    }

    private fun encodePayload(entries: Map<String, SecretEntry>): ByteArray {
        val ordered = entries.entries.sortedWith(
            Comparator<Map.Entry<String, SecretEntry>> { left, right ->
                compareUtf8(left.key, right.key)
            }
        )
        val bytes = ByteArrayOutputStream()
        val data = DataOutputStream(bytes)
        data.writeByte(PAYLOAD_VERSION.toInt())
        data.writeInt(ordered.size)
        for ((key, entry) in ordered) {
            val keyBytes = key.toByteArray(Charsets.UTF_8)
            if (keyBytes.isEmpty()) {
                throw IllegalArgumentException("Secret key name must not be empty")
            }
            if (keyBytes.size > MAX_KEY_BYTES) {
                throw IllegalArgumentException("Secret key name is too long")
            }
            data.writeInt(keyBytes.size)
            data.write(keyBytes)
            when (entry) {
                is SecretEntry.Text -> {
                    val valueBytes = entry.value.toByteArray(Charsets.UTF_8)
                    if (valueBytes.size > MAX_VALUE_BYTES) {
                        throw IllegalArgumentException("Secret value is too large")
                    }
                    data.writeByte(TYPE_STRING.toInt())
                    data.writeInt(valueBytes.size)
                    data.write(valueBytes)
                }
                is SecretEntry.Number -> {
                    data.writeByte(TYPE_LONG.toInt())
                    data.writeLong(entry.value)
                }
            }
        }
        data.flush()
        return bytes.toByteArray()
    }

    private fun decodePayload(payload: ByteArray): Map<String, SecretEntry> {
        if (payload.size < 5) {
            throw corrupted("payload is too short")
        }
        if (payload[0] != PAYLOAD_VERSION) {
            throw corrupted("unsupported payload version")
        }
        var position = 1
        val count = readInt(payload, position)
        position += 4
        if (count < 0) {
            throw corrupted("negative entry count")
        }
        val remaining = (payload.size - position).toLong()
        if (count.toLong() * MIN_ENTRY_BYTES > remaining) {
            throw corrupted("entry count exceeds payload")
        }
        val entries = LinkedHashMap<String, SecretEntry>()
        repeat(count) {
            position = requireRemaining(payload, position, 4, "key length")
            val keyLength = readInt(payload, position)
            position += 4
            if (keyLength <= 0 || keyLength > MAX_KEY_BYTES) {
                throw corrupted("invalid key length")
            }
            position = requireRemaining(payload, position, keyLength, "key")
            val key = decodeUtf8(payload, position, keyLength)
            position += keyLength

            position = requireRemaining(payload, position, 1, "entry type")
            val type = payload[position]
            position += 1
            val entry = when (type) {
                TYPE_STRING -> {
                    position = requireRemaining(payload, position, 4, "value length")
                    val valueLength = readInt(payload, position)
                    position += 4
                    if (valueLength < 0 || valueLength > MAX_VALUE_BYTES) {
                        throw corrupted("invalid value length")
                    }
                    position = requireRemaining(payload, position, valueLength, "value")
                    val value = decodeUtf8(payload, position, valueLength)
                    position += valueLength
                    SecretEntry.Text(value)
                }
                TYPE_LONG -> {
                    position = requireRemaining(payload, position, 8, "long value")
                    val value = readLong(payload, position)
                    position += 8
                    SecretEntry.Number(value)
                }
                else -> throw corrupted("unknown entry type")
            }
            if (entries.put(key, entry) != null) {
                throw corrupted("duplicate entry key")
            }
        }
        if (position != payload.size) {
            throw corrupted("trailing payload bytes")
        }
        return entries
    }

    private fun requireRemaining(
        payload: ByteArray,
        position: Int,
        length: Int,
        field: String
    ): Int {
        if (length < 0 || position < 0 || position > payload.size - length) {
            throw corrupted("truncated $field")
        }
        return position
    }

    private fun decodeUtf8(bytes: ByteArray, offset: Int, length: Int): String {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes, offset, length)).toString()
        } catch (_: CharacterCodingException) {
            throw corrupted("invalid text encoding")
        }
    }

    private fun readInt(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)

    private fun readLong(bytes: ByteArray, offset: Int): Long =
        (readInt(bytes, offset).toLong() shl 32) or
            (readInt(bytes, offset + 4).toLong() and 0xFFFFFFFFL)

    private fun compareUtf8(left: String, right: String): Int {
        if (left == right) return 0
        val leftBytes = left.toByteArray(Charsets.UTF_8)
        val rightBytes = right.toByteArray(Charsets.UTF_8)
        val limit = minOf(leftBytes.size, rightBytes.size)
        for (index in 0 until limit) {
            val difference = (leftBytes[index].toInt() and 0xFF) -
                (rightBytes[index].toInt() and 0xFF)
            if (difference != 0) return difference
        }
        return leftBytes.size - rightBytes.size
    }

    private fun corrupted(reason: String): SecretContainerCorruptedException =
        SecretContainerCorruptedException("Corrupted secret container: $reason")
}
