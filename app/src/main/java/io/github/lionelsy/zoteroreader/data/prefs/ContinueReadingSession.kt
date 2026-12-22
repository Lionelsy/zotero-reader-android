package io.github.lionelsy.zoteroreader.data.prefs

import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Which PDF layout the continue-reading record points at. Stored as a stable identifier; the
 * localized label is resolved from string resources when the card is displayed.
 */
@Serializable
enum class ContinueReadingEdition {
    ORIGINAL,
    SINGLE_COLUMN,
    BILINGUAL_DUAL
}

/**
 * The last reading session remembered across launches for the list-top "continue reading" card.
 * Contains the item title, so it is library data: clearing all data or switching accounts removes
 * it, and it is never part of [AppSettingsSnapshot].
 */
@Serializable
data class ContinueReadingSession(
    val itemKey: String,
    val attachmentKey: String,
    val title: String,
    val pageIndex: Int,
    val totalPages: Int,
    val edition: ContinueReadingEdition = ContinueReadingEdition.ORIGINAL,
    val updatedAtEpochMillis: Long
) {
    fun isValid(): Boolean {
        if (itemKey.isBlank() || attachmentKey.isBlank() || title.isBlank()) return false
        if (updatedAtEpochMillis <= 0L) return false
        if (pageIndex < 0 || totalPages < 0) return false
        if (totalPages > 0 && pageIndex >= totalPages) return false
        return true
    }
}

/**
 * One closed continue-reading card: hides only the exact reading record the user dismissed, until
 * the same item is read again (a newer timestamp) or the record moves to another item.
 */
@Serializable
data class StoredContinueReadingDismissal(
    val itemKey: String,
    val lastReadAtEpochMillis: Long
) {
    fun isValid(): Boolean = itemKey.isNotBlank() && lastReadAtEpochMillis > 0L
}

/** JSON codec for the two continue-reading records kept in the ordinary preferences. */
object ContinueReadingSessionCodec {
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    fun encodeSession(session: ContinueReadingSession): String = json.encodeToString(session)
    fun decodeSession(raw: String?): ContinueReadingSession? = raw
        ?.takeIf { it.isNotBlank() }
        ?.let { runCatching { json.decodeFromString<ContinueReadingSession>(it) }.getOrNull() }
        ?.takeIf { it.isValid() }

    fun encodeDismissal(dismissal: StoredContinueReadingDismissal): String =
        json.encodeToString(dismissal)
    fun decodeDismissal(raw: String?): StoredContinueReadingDismissal? = raw
        ?.takeIf { it.isNotBlank() }
        ?.let { runCatching { json.decodeFromString<StoredContinueReadingDismissal>(it) }.getOrNull() }
        ?.takeIf { it.isValid() }
}
