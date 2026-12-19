package io.github.lionelsy.zoteroreader.data.prefs

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypted container format behaviour for the new Keystore-backed secret store: round trip of
 * strings (Chinese, emoji, empty) and longs (negative, Long.MAX_VALUE), no plaintext key names or
 * values in the container bytes, fresh 12-byte nonce per seal, header/version/tag/nonce/AAD
 * tampering, strict payload validation, and the default AndroidGcmCipher path that takes the nonce
 * from `cipher.iv` instead of a caller-supplied IV.
 *
 * Every production access goes through [SecretV2], which resolves the new production types at run
 * time; on the branch before the implementation every test fails naming the missing behaviour.
 */
class SecretContainerFormatTest {

    // ---- helpers ----

    private fun newKey(): SecretKey =
        KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private fun sampleEntries(): Map<String, Any> = linkedMapOf(
        "zotero_api_key" to SecretV2.text("中文值 😀 emoji 🔐"),
        "onedrive_refresh_token" to SecretV2.text(""),
        "中文键名" to SecretV2.text("多行\n值\t带制表符"),
        "numeric_negative" to SecretV2.number(-42L),
        "numeric_max" to SecretV2.number(Long.MAX_VALUE),
        "numeric_min" to SecretV2.number(Long.MIN_VALUE),
        "empty_string_value" to SecretV2.text("")
    )

    private fun assertEntriesEqual(expected: Map<String, Any>, actual: Map<String, Any>) {
        assertEquals("entry count", expected.size, actual.size)
        assertEquals("entry keys", expected.keys, actual.keys)
        expected.forEach { (key, expectedEntry) ->
            val actualEntry = actual.getValue(key)
            assertEquals("entry kind for $key", SecretV2.isText(expectedEntry), SecretV2.isText(actualEntry))
            assertEquals("entry value for $key", SecretV2.entryValue(expectedEntry), SecretV2.entryValue(actualEntry))
        }
    }

    private fun expectThrows(block: () -> Unit): Throwable {
        try {
            block()
        } catch (error: Throwable) {
            return error
        }
        throw AssertionError("Expected an exception")
    }

    private fun containsBytes(haystack: ByteArray, text: String): Boolean {
        val needle = text.toByteArray(Charsets.UTF_8)
        if (needle.isEmpty()) return true
        if (needle.size > haystack.size) return false
        outer@ for (start in 0..haystack.size - needle.size) {
            for (offset in needle.indices) {
                if (haystack[start + offset] != needle[offset]) continue@outer
            }
            return true
        }
        return false
    }

    private fun assertNoPlaintext(text: String?, vararg secrets: String) {
        val rendered = text ?: return
        secrets.forEach { secret ->
            assertFalse("leaked plaintext $secret in $rendered", rendered.contains(secret))
        }
    }

    /** Test-side payload layout: version(1), count(4), then keyLen/key/type/valueLen/value. */
    private fun payloadOf(entries: List<Pair<String, Pair<Byte, Any>>>): ByteArray {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { data ->
            data.writeByte(SecretV2.PAYLOAD_VERSION.toInt())
            data.writeInt(entries.size)
            for ((key, typed) in entries) {
                val keyBytes = key.toByteArray(Charsets.UTF_8)
                data.writeInt(keyBytes.size)
                data.write(keyBytes)
                val (type, value) = typed
                data.writeByte(type.toInt())
                when (type) {
                    SecretV2.TYPE_LONG -> data.writeLong(value as Long)
                    else -> {
                        val valueBytes = (value as String).toByteArray(Charsets.UTF_8)
                        data.writeInt(valueBytes.size)
                        data.write(valueBytes)
                    }
                }
            }
        }
        return out.toByteArray()
    }

    private fun rawPayload(version: Byte, count: Int, body: ByteArray): ByteArray =
        ByteBuffer.allocate(5 + body.size)
            .order(java.nio.ByteOrder.BIG_ENDIAN)
            .put(version)
            .putInt(count)
            .put(body)
            .array()

    private fun entryBytes(keyBytes: ByteArray, type: Byte, valueLen: Int, valueBytes: ByteArray): ByteArray {
        val buffer = ByteBuffer.allocate(4 + keyBytes.size + 1 + 4 + valueBytes.size)
            .order(java.nio.ByteOrder.BIG_ENDIAN)
        buffer.putInt(keyBytes.size).put(keyBytes).put(type).putInt(valueLen).put(valueBytes)
        return buffer.array()
    }

    private var ivCounter = 0

    private fun freshFixedIv(): ByteArray {
        ivCounter++
        return ByteArray(12) { index -> (index + ivCounter * 17).toByte() }
    }

    private fun encryptWithSoftwareCipher(
        key: SecretKey,
        plaintext: ByteArray,
        aad: ByteArray,
        iv: ByteArray
    ): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        cipher.updateAAD(aad)
        return cipher.doFinal(plaintext)
    }

    private fun assembleContainer(version: Byte, iv: ByteArray, ciphertext: ByteArray): ByteArray =
        SecretV2.MAGIC.toByteArray(Charsets.US_ASCII) + byteArrayOf(version) + iv + ciphertext

    private fun openRawPayload(payload: ByteArray, key: SecretKey): Map<String, Any> {
        val iv = freshFixedIv()
        val ciphertext = encryptWithSoftwareCipher(key, payload, SecretV2.canonicalAad(), iv)
        val container = assembleContainer(SecretV2.FORMAT_VERSION, iv, ciphertext)
        return SecretV2.formatOpen(container, key)
    }

    // ---- round trip and secrecy ----

    @Test
    fun containerRoundTripHidesKeysAndValuesAndPreservesTypes() {
        val key = newKey()
        val entries = sampleEntries()
        val container = SecretV2.formatSeal(entries, key)

        assertEquals("magic header", "ZRSC", String(container.copyOfRange(0, 4), Charsets.US_ASCII))
        assertTrue("format version", container[4] == SecretV2.FORMAT_VERSION)
        assertEquals("header nonce length", 12, container.copyOfRange(5, 17).size)

        val opened = SecretV2.formatOpen(container, key)
        assertEntriesEqual(entries, opened)

        for ((entryKey, entry) in entries) {
            assertFalse("container leaked key name $entryKey", containsBytes(container, entryKey))
            val value = SecretV2.entryValue(entry)
            if (value is String && value.isNotEmpty()) {
                assertFalse("container leaked value of $entryKey", containsBytes(container, value))
            }
        }
        assertFalse(containsBytes(container, "9223372036854775807"))
        assertFalse(containsBytes(container, "-9223372036854775808"))
    }

    // ---- nonce uniqueness ----

    @Test
    fun nonceIsFreshForEverySealAndCiphertextDiffers() {
        val key = newKey()
        val entries = mapOf(
            "nonce_key" to SecretV2.text("nonce-value"),
            "nonce_number" to SecretV2.number(42L)
        )
        val nonces = ArrayList<String>()
        val ciphertexts = ArrayList<String>()
        repeat(64) {
            val container = SecretV2.formatSeal(entries, key)
            assertTrue(container.size > SecretV2.HEADER_SIZE + SecretV2.TAG_SIZE)
            val nonce = container.copyOfRange(5, 17)
            assertEquals("each header nonce must be 12 bytes", 12, nonce.size)
            nonces += nonce.joinToString("") { byte -> "%02x".format(byte.toInt() and 0xFF) }
            ciphertexts += container.copyOfRange(17, container.size)
                .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xFF) }
        }
        assertTrue("at least 60 of 64 seals must have unique nonces", nonces.toSet().size >= 60)
        assertEquals("every seal must produce a different ciphertext", 64, ciphertexts.toSet().size)

        val cipher = SecretV2.androidGcmCipher()
        repeat(8) {
            val sealed = SecretV2.gcmSeal(cipher, key, SecretV2.canonicalAad(), byteArrayOf(1, 2, 3))
            assertEquals("AndroidGcmCipher must use a 12-byte nonce", 12, SecretV2.payloadNonce(sealed).size)
        }
    }

    // ---- header / tamper / AAD ----

    @Test
    fun headerVersionAndMagicTamperingAreRejected() {
        val key = newKey()
        val container = SecretV2.formatSeal(mapOf("tamper_key" to SecretV2.text("tamper-value")), key)

        val badVersion = container.copyOf().also { it[4] = 2 }
        val versionFailure = expectThrows { SecretV2.formatOpen(badVersion, key) }
        assertTrue(
            "version 2 must raise SecretContainerCorruptedException: $versionFailure",
            SecretV2.isCorruption(versionFailure)
        )
        assertNoPlaintext(versionFailure.toString(), "tamper_key", "tamper-value")

        val badMagic = container.copyOf().also { it[0] = 'X'.code.toByte() }
        val magicFailure = expectThrows { SecretV2.formatOpen(badMagic, key) }
        assertTrue(
            "bad magic must raise SecretContainerCorruptedException: $magicFailure",
            SecretV2.isCorruption(magicFailure)
        )
        assertNoPlaintext(magicFailure.toString(), "tamper_key", "tamper-value")
    }

    @Test
    fun truncatedContainersAreRejected() {
        val key = newKey()
        val container = SecretV2.formatSeal(mapOf("truncate_key" to SecretV2.text("truncate-value")), key)
        assertTrue("seed container must be longer than all test lengths", container.size > 32)

        for (size in listOf(0, 4, 5, 16, 17, 32)) {
            val truncated = container.copyOfRange(0, size)
            val failure = expectThrows { SecretV2.formatOpen(truncated, key) }
            assertTrue("truncation to $size bytes must be corrupt: $failure", SecretV2.isCorruption(failure))
            assertNoPlaintext(failure.toString(), "truncate_key", "truncate-value")
        }

        val cutCiphertext = container.copyOfRange(0, container.size - 1)
        val cutFailure = expectThrows { SecretV2.formatOpen(cutCiphertext, key) }
        assertTrue("cut ciphertext must fail authentication: $cutFailure", cutFailure is AEADBadTagException)
    }

    @Test
    fun tamperedNonceCiphertextTagAndWrongKeyFailAuthentication() {
        val key = newKey()
        val container = SecretV2.formatSeal(mapOf("auth_key" to SecretV2.text("auth-value")), key)
        assertTrue(container.size > SecretV2.HEADER_SIZE + SecretV2.TAG_SIZE)

        val flippedCiphertext = container.copyOf().also {
            it[SecretV2.HEADER_SIZE] = (it[SecretV2.HEADER_SIZE].toInt() xor 1).toByte()
        }
        val ciphertextFailure = expectThrows { SecretV2.formatOpen(flippedCiphertext, key) }
        assertTrue(
            "flipped ciphertext must raise AEADBadTagException: $ciphertextFailure",
            ciphertextFailure is AEADBadTagException
        )

        val flippedTag = container.copyOf().also {
            it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte()
        }
        val tagFailure = expectThrows { SecretV2.formatOpen(flippedTag, key) }
        assertTrue("flipped tag must raise AEADBadTagException: $tagFailure", tagFailure is AEADBadTagException)

        val flippedNonce = container.copyOf().also {
            it[SecretV2.NONCE_OFFSET] = (it[SecretV2.NONCE_OFFSET].toInt() xor 1).toByte()
        }
        val nonceFailure = expectThrows { SecretV2.formatOpen(flippedNonce, key) }
        assertTrue("flipped nonce must raise AEADBadTagException: $nonceFailure", nonceFailure is AEADBadTagException)

        val otherKey = newKey()
        val keyFailure = expectThrows { SecretV2.formatOpen(container, otherKey) }
        assertTrue("another AES key must raise AEADBadTagException: $keyFailure", keyFailure is AEADBadTagException)
    }

    @Test
    fun aadBindsDomainMagicAndVersionWithFixedIvTestContainer() {
        val key = newKey()
        val payload = payloadOf(listOf("aad-key" to (SecretV2.TYPE_STRING to "aad-value")))
        val iv = ByteArray(12) { index -> (0x40 + index).toByte() }

        // Control: the canonical AAD opens a container built with the documented payload layout.
        val canonicalCiphertext = encryptWithSoftwareCipher(key, payload, SecretV2.canonicalAad(), iv)
        val canonicalContainer = assembleContainer(SecretV2.FORMAT_VERSION, iv, canonicalCiphertext)
        val opened = SecretV2.formatOpen(canonicalContainer, key)
        assertEquals(setOf("aad-key"), opened.keys)
        assertTrue(SecretV2.isText(opened.getValue("aad-key")))
        assertEquals("aad-value", SecretV2.entryValue(opened.getValue("aad-key")))

        val otherDomainAad = (SecretV2.AAD_DOMAIN + ".other").toByteArray(Charsets.UTF_8) +
            SecretV2.MAGIC.toByteArray(Charsets.US_ASCII) +
            byteArrayOf(SecretV2.FORMAT_VERSION)
        val otherDomainCiphertext = encryptWithSoftwareCipher(key, payload, otherDomainAad, iv)
        val otherDomainContainer = assembleContainer(SecretV2.FORMAT_VERSION, iv, otherDomainCiphertext)
        val otherDomainFailure = expectThrows { SecretV2.formatOpen(otherDomainContainer, key) }
        assertTrue(
            "a different AAD domain must fail authentication: $otherDomainFailure",
            otherDomainFailure is AEADBadTagException
        )

        val otherVersionAad = SecretV2.AAD_DOMAIN.toByteArray(Charsets.UTF_8) +
            SecretV2.MAGIC.toByteArray(Charsets.US_ASCII) +
            byteArrayOf(2)
        val otherVersionCiphertext = encryptWithSoftwareCipher(key, payload, otherVersionAad, iv)
        val otherVersionContainer = assembleContainer(SecretV2.FORMAT_VERSION, iv, otherVersionCiphertext)
        val otherVersionFailure = expectThrows { SecretV2.formatOpen(otherVersionContainer, key) }
        assertTrue(
            "a different header version in the AAD must fail authentication: $otherVersionFailure",
            otherVersionFailure is AEADBadTagException
        )
    }

    @Test
    fun formatSealsThroughInjectedCipherWithBoundAadAndHeaderLayout() {
        val key = newKey()
        var capturedAad: ByteArray? = null
        var capturedPlaintext: ByteArray? = null
        val nonce = ByteArray(12) { 7 }
        val ciphertext = byteArrayOf(9, 8, 7, 6)
        val cipher = SecretV2.gcmCipher(
            seal = { _, aad, plaintext ->
                capturedAad = aad
                capturedPlaintext = plaintext
                SecretV2.sealedPayload(nonce, ciphertext)
            },
            open = { _, _, _, _ -> throw AssertionError("open must not be called by seal") }
        )

        val container = SecretV2.formatSeal(
            mapOf("aad_capture_key" to SecretV2.text("aad-capture-value")),
            key,
            cipher
        )

        assertArrayEquals("AAD must bind domain, magic and format version", SecretV2.canonicalAad(), capturedAad!!)
        assertNotNull("seal must hand the payload to the cipher", capturedPlaintext)
        assertTrue(
            "payload must start with the payload version byte",
            capturedPlaintext!!.isNotEmpty() && capturedPlaintext!![0] == SecretV2.PAYLOAD_VERSION
        )
        assertEquals("ZRSC", String(container.copyOfRange(0, 4), Charsets.US_ASCII))
        assertTrue("format version", container[4] == SecretV2.FORMAT_VERSION)
        assertArrayEquals(nonce, container.copyOfRange(5, 17))
        assertArrayEquals(ciphertext, container.copyOfRange(17, container.size))
    }

    // ---- malformed payload structure ----

    @Test
    fun malformedPayloadsAreRejectedAsCorrupted() {
        val key = newKey()
        val valid = payloadOf(listOf("k" to (SecretV2.TYPE_STRING to "v")))

        val cases = linkedMapOf<String, ByteArray>()
        cases["payload version 2"] = rawPayload(2, 0, byteArrayOf())
        cases["unknown type 3"] = rawPayload(
            SecretV2.PAYLOAD_VERSION,
            1,
            entryBytes("badtype".toByteArray(), 3, 1, "v".toByteArray())
        )
        cases["duplicate key"] = rawPayload(
            SecretV2.PAYLOAD_VERSION,
            2,
            entryBytes("dup".toByteArray(), SecretV2.TYPE_STRING, 1, "a".toByteArray()) +
                entryBytes("dup".toByteArray(), SecretV2.TYPE_STRING, 1, "b".toByteArray())
        )
        cases["trailing bytes"] = valid + byteArrayOf(0)
        cases["truncated key"] = rawPayload(
            SecretV2.PAYLOAD_VERSION,
            1,
            ByteBuffer.allocate(6).order(java.nio.ByteOrder.BIG_ENDIAN)
                .putInt(5)
                .put(byteArrayOf('k'.code.toByte(), 'e'.code.toByte()))
                .array()
        )
        cases["truncated value"] = rawPayload(
            SecretV2.PAYLOAD_VERSION,
            1,
            ByteBuffer.allocate(4 + 1 + 1 + 4 + 1).order(java.nio.ByteOrder.BIG_ENDIAN)
                .putInt(1).put('k'.code.toByte()).put(SecretV2.TYPE_STRING)
                .putInt(5).put('v'.code.toByte()).array()
        )
        cases["empty key"] = rawPayload(
            SecretV2.PAYLOAD_VERSION,
            1,
            ByteBuffer.allocate(4 + 1 + 4 + 1).order(java.nio.ByteOrder.BIG_ENDIAN)
                .putInt(0).put(SecretV2.TYPE_STRING).putInt(1).put('v'.code.toByte()).array()
        )
        cases["negative key length"] = rawPayload(
            SecretV2.PAYLOAD_VERSION,
            1,
            ByteBuffer.allocate(4).putInt(-1).array()
        )
        cases["huge key length"] = rawPayload(
            SecretV2.PAYLOAD_VERSION,
            1,
            ByteBuffer.allocate(4).putInt(Int.MAX_VALUE).array()
        )
        cases["negative value length"] = rawPayload(
            SecretV2.PAYLOAD_VERSION,
            1,
            ByteBuffer.allocate(4 + 1 + 1 + 4).order(java.nio.ByteOrder.BIG_ENDIAN)
                .putInt(1).put('k'.code.toByte()).put(SecretV2.TYPE_STRING).putInt(-1).array()
        )
        cases["huge value length"] = rawPayload(
            SecretV2.PAYLOAD_VERSION,
            1,
            ByteBuffer.allocate(4 + 1 + 1 + 4 + 1).order(java.nio.ByteOrder.BIG_ENDIAN)
                .putInt(1).put('k'.code.toByte()).put(SecretV2.TYPE_STRING)
                .putInt(Int.MAX_VALUE).put('v'.code.toByte()).array()
        )
        cases["invalid utf8 key"] = rawPayload(
            SecretV2.PAYLOAD_VERSION,
            1,
            ByteBuffer.allocate(4 + 2 + 1 + 4 + 1).order(java.nio.ByteOrder.BIG_ENDIAN)
                .putInt(2).put(byteArrayOf(0xC3.toByte(), 0x28)).put(SecretV2.TYPE_STRING)
                .putInt(1).put('v'.code.toByte()).array()
        )
        cases["invalid utf8 value"] = rawPayload(
            SecretV2.PAYLOAD_VERSION,
            1,
            ByteBuffer.allocate(4 + 3 + 1 + 4 + 2).order(java.nio.ByteOrder.BIG_ENDIAN)
                .putInt(3).put("bad".toByteArray()).put(SecretV2.TYPE_STRING)
                .putInt(2).put(byteArrayOf(0xFF.toByte(), 0xFE.toByte())).array()
        )
        cases["huge entry count"] = rawPayload(SecretV2.PAYLOAD_VERSION, Int.MAX_VALUE, byteArrayOf())
        cases["negative entry count"] = rawPayload(SecretV2.PAYLOAD_VERSION, -1, byteArrayOf())

        for ((name, payload) in cases) {
            val outcome = try {
                openRawPayload(payload, key)
                null
            } catch (error: Throwable) {
                error
            }
            assertNotNull("$name must be rejected", outcome)
            val failure = outcome!!
            assertTrue(
                "$name must raise SecretContainerCorruptedException, was $failure",
                SecretV2.isCorruption(failure)
            )
            assertNoPlaintext(failure.message, "badtype")
            assertNoPlaintext(failure.toString(), "badtype")
        }
    }

    @Test
    fun oversizedContainerIsRejected() {
        val key = newKey()
        val oversized = ByteArray(SecretV2.MAX_CONTAINER_BYTES + 1)
        oversized[0] = 'Z'.code.toByte()
        oversized[1] = 'R'.code.toByte()
        oversized[2] = 'S'.code.toByte()
        oversized[3] = 'C'.code.toByte()
        oversized[4] = SecretV2.FORMAT_VERSION

        val failure = expectThrows { SecretV2.formatOpen(oversized, key) }
        assertTrue("oversized container must be corrupt: $failure", SecretV2.isCorruption(failure))
    }

    // ---- default cipher path ----

    @Test
    fun defaultCipherUsesGeneratedNonceAndOpenDecryptsWithParsedNonce() {
        val key = newKey()
        val entries = mapOf(
            "default_key" to SecretV2.text("default-value"),
            "default_long" to SecretV2.number(123L)
        )
        val container = SecretV2.formatSealDefault(entries, key)
        val nonce = container.copyOfRange(5, 17)
        assertEquals(12, nonce.size)

        val independent = SecretV2.gcmSeal(
            SecretV2.androidGcmCipher(),
            key,
            SecretV2.canonicalAad(),
            byteArrayOf(1)
        )
        assertEquals(12, SecretV2.payloadNonce(independent).size)

        val ciphertext = container.copyOfRange(SecretV2.HEADER_SIZE, container.size)
        val plaintext = SecretV2.gcmOpen(
            SecretV2.androidGcmCipher(),
            key,
            nonce,
            SecretV2.canonicalAad(),
            ciphertext
        )
        assertTrue("direct open with the parsed nonce must decrypt the payload", plaintext.isNotEmpty())
        assertTrue("payload version", plaintext[0] == SecretV2.PAYLOAD_VERSION)

        assertEntriesEqual(entries, SecretV2.formatOpenDefault(container, key))
    }
}
