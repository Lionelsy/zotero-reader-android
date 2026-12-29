package io.github.lionelsy.zoteroreader.data.db

import androidx.room.Entity
import androidx.room.Fts4
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "collections",
    indices = [
        Index(value = ["parentKey"]),
        Index(value = ["isDeleted"])
    ]
)
data class CollectionEntity(
    @PrimaryKey val key: String,
    val name: String,
    val parentKey: String? = null,
    val version: Long = 0L,
    val isDeleted: Boolean = false
)

@Entity(
    tableName = "items",
    indices = [
        Index(value = ["dateAdded"]),
        Index(value = ["dateModified"]),
        Index(value = ["lastReadAt"]),
        Index(value = ["isRead"]),
        Index(value = ["deleted", "isTrashed"]),
        Index(value = ["deleted", "isTrashed", "dateAdded"]),
        Index(value = ["isRead", "deleted", "isTrashed", "dateAdded"]),
        Index(value = ["deleted", "isTrashed", "key"])
    ]
)
data class ItemEntity(
    @PrimaryKey val key: String,
    val itemType: String,
    val title: String,
    val creatorsJson: String = "[]",
    val creatorsSummary: String = "",
    val date: String = "",
    val year: String = "",
    val publicationTitle: String = "",
    val doi: String = "",
    val url: String = "",
    val abstractNote: String = "",
    val extra: String = "",
    val citationKey: String = "",
    val volume: String = "",
    val issue: String = "",
    val pages: String = "",
    val publisher: String = "",
    val dateAdded: String = "",
    val dateModified: String = "",
    val version: Long = 0L,
    val deleted: Boolean = false,
    val isTrashed: Boolean = false,
    val isRead: Boolean = false,
    val lastReadAt: Long = 0L,
    val hasPdfAttachment: Boolean = false,
    val hasBilingualDualPdf: Boolean = false,
    val hasCachedPdf: Boolean = false
)

@Entity(
    tableName = "item_collections",
    primaryKeys = ["itemKey", "collectionKey"],
    indices = [
        Index(value = ["itemKey"]),
        Index(value = ["collectionKey"])
    ]
)
data class ItemCollectionCrossRef(
    val itemKey: String,
    val collectionKey: String
)

@Entity(
    tableName = "item_tags",
    primaryKeys = ["itemKey", "tag"],
    indices = [
        Index(value = ["itemKey"]),
        Index(value = ["tag"]),
        Index(value = ["isAutomatic"]),
        Index(value = ["isAutomatic", "itemKey"])
    ]
)
data class ItemTagEntity(
    val itemKey: String,
    val tag: String,
    val isAutomatic: Boolean = false
)

@Entity(
    tableName = "notes",
    indices = [
        Index(value = ["parentItemKey"]),
        Index(value = ["dateModified"]),
        Index(value = ["isDeleted"]),
        Index(value = ["parentItemKey", "isDeleted"]),
        Index(value = ["isDeleted", "dateModified"]),
        Index(value = ["parentItemKey", "isDeleted", "dateModified"])
    ]
)
data class NoteEntity(
    @PrimaryKey val key: String,
    val parentItemKey: String? = null,
    val title: String = "",
    val htmlContent: String = "",
    val plainText: String = "",
    val dateAdded: String = "",
    val dateModified: String = "",
    val version: Long = 0L,
    val isDeleted: Boolean = false
)

@Entity(
    tableName = "attachments",
    indices = [
        Index(value = ["parentItemKey"]),
        Index(value = ["localCachePath"]),
        Index(value = ["lastOpenedAt"]),
        Index(value = ["isBilingualDual"]),
        Index(value = ["isDeleted"]),
        Index(value = ["parentItemKey", "isDeleted", "isBilingualDual"])
    ]
)
data class AttachmentEntity(
    @PrimaryKey val key: String,
    val parentItemKey: String? = null,
    val title: String = "",
    val filename: String = "",
    val contentType: String = "",
    val linkMode: String = "",
    val md5: String? = null,
    val mtime: Long? = null,
    val tagsJson: String = "[]",
    val isBilingualDual: Boolean = false,
    val localCachePath: String? = null,
    val remoteETag: String? = null,
    val cachedSizeBytes: Long = 0L,
    val lastOpenedAt: Long = 0L,
    val lastReadPage: Int = 0,
    val totalPages: Int = 0,
    val version: Long = 0L,
    val isDeleted: Boolean = false
) {
    fun isPdf(): Boolean =
        contentType.equals("application/pdf", ignoreCase = true) ||
            filename.endsWith(".pdf", ignoreCase = true)

    fun isCachedLocally(): Boolean = !localCachePath.isNullOrBlank()
}

@Entity(
    tableName = "annotations",
    indices = [
        Index(value = ["parentAttachmentKey"]),
        Index(value = ["sortIndex"]),
        Index(value = ["isDeleted"])
    ]
)
data class AnnotationEntity(
    @PrimaryKey val key: String,
    val parentAttachmentKey: String,
    val type: String = "highlight",
    val text: String = "",
    val comment: String = "",
    val color: String = "",
    val pageLabel: String = "",
    val sortIndex: String = "",
    val dateModified: String = "",
    val version: Long = 0L,
    val isDeleted: Boolean = false
)

/**
 * Manually maintained FTS4 index over searchable item metadata, tags and note text.
 *
 * [itemKey] is a random 8-character Zotero key, not document content, so it is declared
 * `notindexed`: prefix queries such as `q*` must not match papers merely because their random
 * key starts with `q`. The key is still stored so the index can be joined back to `items`.
 *
 * [creatorsSummary] holds only what the list shows ("First et al." for three or more authors);
 * [creatorsText] holds every author's name spellings, so a second or third author is searchable.
 */
@Fts4(notIndexed = ["itemKey"])
@Entity(tableName = "item_fts")
data class ItemFtsEntity(
    val itemKey: String,
    val title: String,
    val creatorsSummary: String,
    val creatorsText: String,
    val publicationTitle: String,
    val abstractNote: String,
    val tagsText: String,
    val notesText: String
)

/**
 * The user's manual original <-> translation pair for one item. Either side may be missing while
 * the user picks the second file; a row with one side is stored but does not pair anything yet.
 *
 * The pair is local-only: it is not part of the Zotero sync payload and is wiped together with the
 * rest of the library.
 */
@Entity(tableName = "bilingual_pairs")
data class BilingualPairEntity(
    @PrimaryKey val itemKey: String,
    val originalAttachmentKey: String? = null,
    val bilingualAttachmentKey: String? = null
)

@Entity(tableName = "sync_state")
data class SyncStateEntity(
    @PrimaryKey val id: Int = SINGLETON_ID,
    val libraryVersion: Long = 0L,
    val lastSyncTimestamp: Long = 0L,
    val lastCollectionVersion: Long = 0L,
    val lastError: String? = null,
    val totalItemsSynced: Int = 0
) {
    companion object {
        const val SINGLETON_ID = 1
    }
}
