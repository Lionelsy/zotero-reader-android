package io.github.lionelsy.zoteroreader.data.zotero

import io.github.lionelsy.zoteroreader.data.db.AnnotationEntity
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.CollectionEntity
import io.github.lionelsy.zoteroreader.data.db.ItemCollectionCrossRef
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.db.ItemTagEntity
import io.github.lionelsy.zoteroreader.data.db.NoteEntity
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

@Serializable
data class ZoteroKeyResponseDto(
    val key: String? = null,
    val userID: JsonPrimitive? = null,
    val username: String? = null,
    val displayName: String? = null,
    val access: JsonElement? = null
)

@Serializable
data class ZoteroKeyAccessDto(
    val user: JsonElement? = null,
    val groups: JsonElement? = null
)

@Serializable
data class ZoteroPermissionSetDto(
    val library: Boolean? = null,
    val files: Boolean? = null,
    val notes: Boolean? = null,
    val write: Boolean? = null
)

@Serializable
data class ZoteroCollectionEnvelopeDto(
    val key: String? = null,
    val version: Long? = null,
    val data: ZoteroCollectionDataDto? = null
)

@Serializable
data class ZoteroCollectionDataDto(
    val key: String? = null,
    val version: Long? = null,
    val name: String? = null,
    val parentCollection: JsonElement? = null,
    val deleted: JsonElement? = null
)

@Serializable
data class ZoteroCreatorDto(
    val creatorType: String = "author",
    val firstName: String? = null,
    val lastName: String? = null,
    val name: String? = null
)

@Serializable
data class ZoteroTagDto(
    val tag: String = "",
    val type: Int? = null
)

@Serializable
data class ZoteroItemMetaDto(
    val creatorSummary: String? = null,
    val parsedDate: String? = null,
    val numChildren: Int? = null
)

@Serializable
data class ZoteroItemEnvelopeDto(
    val key: String? = null,
    val version: Long? = null,
    val meta: JsonElement? = null,
    val data: JsonObject? = null
)

@Serializable
data class ZoteroDeletedResponseDto(
    val collections: List<String> = emptyList(),
    val items: List<String> = emptyList(),
    val searches: List<String> = emptyList(),
    val tags: List<String> = emptyList()
)

data class ParsedCollectionsPage(
    val collections: List<CollectionEntity>,
    val rawCount: Int,
    val maxVersion: Long
)

data class ParsedLibraryItem(
    val item: ItemEntity,
    val collectionRefs: List<ItemCollectionCrossRef>,
    val tags: List<ItemTagEntity>
)

data class ParsedItemsBatch(
    val items: List<ItemEntity> = emptyList(),
    val itemKeysForRelations: List<String> = emptyList(),
    val collectionRefs: List<ItemCollectionCrossRef> = emptyList(),
    val tags: List<ItemTagEntity> = emptyList(),
    val attachments: List<AttachmentEntity> = emptyList(),
    val notes: List<NoteEntity> = emptyList(),
    val annotations: List<AnnotationEntity> = emptyList(),
    val maxVersion: Long = 0L,
    /** Number of JSON records in the response, including records that failed to parse. */
    val rawCount: Int = 0,
    /**
     * Keys whose typed parse failed (transient truncation / partially serialized payload).
     * The sync engine keeps its checkpoint below [failedParseMinVersion] so the next run
     * re-fetches them instead of advancing past silently dropped records.
     */
    val failedParseKeys: List<String> = emptyList(),
    /** Version of each failed key; lets the engine cap only for non-quarantined failures. */
    val failedParseVersions: Map<String, Long> = emptyMap(),
    val failedParseMinVersion: Long = 0L,
    /**
     * Records whose envelope/key/version could not be identified. The engine holds the
     * checkpoint below the affected batch and quarantines it after repeated failures.
     */
    val unidentifiedParseFailureCount: Int = 0
)
