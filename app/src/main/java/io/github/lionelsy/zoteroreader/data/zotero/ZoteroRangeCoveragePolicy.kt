package io.github.lionelsy.zoteroreader.data.zotero

internal data class RequestedKeyVersion(
    val key: String,
    val expectedVersion: Long
)

internal enum class RangeKeyCoverage {
    PREFETCHED_COVERED,
    RESPONSE_COVERED,
    PERSISTED_COVERED,
    TOMBSTONE_CONFIRMED,
    LEGACY_NO_CONTENT,
    PARSE_FAILED,
    UNIDENTIFIED_DEFERRED,
    DUPLICATE_OR_MIXED_RECORD,
    STALE_RESPONSE,
    MISSING_FROM_RESPONSE;

    val isUncovered: Boolean
        get() = this == STALE_RESPONSE ||
            this == MISSING_FROM_RESPONSE ||
            this == DUPLICATE_OR_MIXED_RECORD
}

internal data class ResponseRecordSummary(
    val versionsByKey: Map<String, List<Long>>,
    val recordCounts: Map<String, Int>
) {
    val duplicateOrMixedKeys: Set<String> = recordCounts.filterValues { it > 1 }.keys

    fun maxVersion(key: String): Long? = versionsByKey[key]?.maxOrNull()
}

internal data class RangeCoverageInput(
    val requested: List<RequestedKeyVersion>,
    val responseRecords: ResponseRecordSummary,
    val failedParseKeys: Set<String>,
    val unidentifiedFailureCount: Int,
    val prefetchedVersions: Map<String, Long>,
    val confirmedDeletedKeys: Set<String>,
    val persistedVersions: Map<String, Long>,
    val legacyNoContent: Boolean = false
)

internal data class RangeKeyVerdict(
    val key: String,
    val expectedVersion: Long,
    val coverage: RangeKeyCoverage
)

internal data class RangeCoverageDecision(
    val verdicts: List<RangeKeyVerdict>,
    val uncoveredMinVersion: Long?,
    val uncoveredCap: Long?,
    val actionableUncoveredKeys: List<String>,
    val staleKeys: Set<String>,
    val missingKeys: Set<String>,
    val duplicateOrMixedKeys: Set<String>,
    val deferredKeys: Set<String>,
    val unresolvedKeys: Set<String>,
    val suppressSyntheticFailureCap: Boolean
) {
    fun coverageOf(key: String): RangeKeyCoverage? =
        verdicts.firstOrNull { it.key == key }?.coverage
}

internal object ZoteroRangeCoveragePolicy {
    fun responseRecordSummary(batch: ParsedItemsBatch): ResponseRecordSummary {
        val recordCounts = LinkedHashMap<String, Int>()
        val versionsByKey = LinkedHashMap<String, MutableList<Long>>()
        fun record(key: String, version: Long?) {
            recordCounts[key] = (recordCounts[key] ?: 0) + 1
            if (version != null) {
                versionsByKey.getOrPut(key) { ArrayList() }.add(version)
            }
        }
        for (item in batch.items) record(item.key, item.version)
        for (note in batch.notes) record(note.key, note.version)
        for (attachment in batch.attachments) record(attachment.key, attachment.version)
        for (annotation in batch.annotations) record(annotation.key, annotation.version)
        for (key in batch.failedParseKeys) {
            val failedVersion = batch.failedParseVersions[key]
            record(key, failedVersion?.takeIf { it > 0L })
        }
        return ResponseRecordSummary(
            versionsByKey = versionsByKey.mapValues { it.value.toList() },
            recordCounts = recordCounts
        )
    }

    fun keysNeedingPersistedLookup(input: RangeCoverageInput): List<String> {
        val expectedByKey = LinkedHashMap<String, Long>()
        for (entry in input.requested) expectedByKey.putIfAbsent(entry.key, entry.expectedVersion)
        val result = ArrayList<String>()
        for ((key, expected) in expectedByKey) {
            val prefetched = input.prefetchedVersions[key]
            val prefetchedCovers = prefetched != null && prefetched >= expected
            val failed = key in input.failedParseKeys
            val hasResponseRecord = input.responseRecords.maxVersion(key) != null
            val tombstoned = key in input.confirmedDeletedKeys
            val needsLookup = !input.legacyNoContent &&
                !prefetchedCovers &&
                !failed &&
                !hasResponseRecord &&
                !tombstoned
            if (needsLookup) result += key
        }
        return result
    }

    fun classify(
        input: RangeCoverageInput,
        floorLibraryVersion: Long
    ): RangeCoverageDecision {
        val expectedByKey = LinkedHashMap<String, Long>()
        for (entry in input.requested) expectedByKey.putIfAbsent(entry.key, entry.expectedVersion)
        val summary = input.responseRecords
        val duplicateKeys = expectedByKey.keys.filterTo(LinkedHashSet()) {
            it in summary.duplicateOrMixedKeys
        }
        val staleKeys = LinkedHashSet<String>()
        for ((key, expected) in expectedByKey) {
            val versions = summary.versionsByKey[key]
            if (versions != null && versions.any { it < expected }) staleKeys += key
        }
        val resolvedKeys = HashSet<String>()
        for ((key, expected) in expectedByKey) {
            if (key in duplicateKeys) continue
            val prefetched = input.prefetchedVersions[key]
            val persisted = input.persistedVersions[key]
            val responseVersion = summary.maxVersion(key)
            val responseCovered = key !in duplicateKeys &&
                responseVersion != null && responseVersion >= expected
            val covered = input.legacyNoContent ||
                (prefetched != null && prefetched >= expected) ||
                (persisted != null && persisted >= expected) ||
                key in input.confirmedDeletedKeys ||
                responseCovered ||
                key in input.failedParseKeys
            if (covered) resolvedKeys += key
        }
        val unresolvedKeys = expectedByKey.keys.filterNot { it in resolvedKeys }
        val unresolvedKeySet = unresolvedKeys.toSet()
        val deferMissing = unresolvedKeys.size <= input.unidentifiedFailureCount
        val suppressSyntheticFailureCap = unresolvedKeys.size > input.unidentifiedFailureCount
        val verdicts = ArrayList<RangeKeyVerdict>(expectedByKey.size)
        for ((key, expected) in expectedByKey) {
            val prefetched = input.prefetchedVersions[key]
            val persisted = input.persistedVersions[key]
            val responseVersion = summary.maxVersion(key)
            val coverage = when {
                input.legacyNoContent -> RangeKeyCoverage.LEGACY_NO_CONTENT
                key in duplicateKeys -> RangeKeyCoverage.DUPLICATE_OR_MIXED_RECORD
                prefetched != null && prefetched >= expected -> RangeKeyCoverage.PREFETCHED_COVERED
                key in input.failedParseKeys -> RangeKeyCoverage.PARSE_FAILED
                responseVersion != null && responseVersion >= expected -> RangeKeyCoverage.RESPONSE_COVERED
                responseVersion != null -> RangeKeyCoverage.STALE_RESPONSE
                key in input.confirmedDeletedKeys -> RangeKeyCoverage.TOMBSTONE_CONFIRMED
                persisted != null && persisted >= expected -> RangeKeyCoverage.PERSISTED_COVERED
                deferMissing && key in unresolvedKeySet -> RangeKeyCoverage.UNIDENTIFIED_DEFERRED
                else -> RangeKeyCoverage.MISSING_FROM_RESPONSE
            }
            verdicts += RangeKeyVerdict(key, expected, coverage)
        }
        val actionable = verdicts.filter {
            it.coverage.isUncovered && it.expectedVersion > floorLibraryVersion
        }
        val uncoveredMinVersion = actionable.minOfOrNull { it.expectedVersion }
        val uncoveredCap = uncoveredMinVersion?.let { (it - 1L).coerceAtLeast(floorLibraryVersion) }
        val missingKeys = verdicts
            .filter { it.coverage == RangeKeyCoverage.MISSING_FROM_RESPONSE }
            .mapTo(LinkedHashSet()) { it.key }
        val deferredKeys = verdicts
            .filter { it.coverage == RangeKeyCoverage.UNIDENTIFIED_DEFERRED }
            .mapTo(LinkedHashSet()) { it.key }
        return RangeCoverageDecision(
            verdicts = verdicts,
            uncoveredMinVersion = uncoveredMinVersion,
            uncoveredCap = uncoveredCap,
            actionableUncoveredKeys = actionable.map { it.key },
            staleKeys = staleKeys,
            missingKeys = missingKeys,
            duplicateOrMixedKeys = duplicateKeys,
            deferredKeys = deferredKeys,
            unresolvedKeys = unresolvedKeySet,
            suppressSyntheticFailureCap = suppressSyntheticFailureCap
        )
    }

    fun filterStaleEntities(
        batch: ParsedItemsBatch,
        staleKeys: Set<String>,
        duplicateOrMixedKeys: Set<String> = emptySet()
    ): ParsedItemsBatch {
        if (staleKeys.isEmpty() && duplicateOrMixedKeys.isEmpty()) return batch
        val filteredKeys = staleKeys + duplicateOrMixedKeys
        return batch.copy(
            items = batch.items.filterNot { it.key in filteredKeys },
            itemKeysForRelations = batch.itemKeysForRelations.filterNot { it in filteredKeys },
            collectionRefs = batch.collectionRefs.filterNot { it.itemKey in filteredKeys },
            tags = batch.tags.filterNot { it.itemKey in filteredKeys },
            attachments = batch.attachments.filterNot { it.key in filteredKeys },
            notes = batch.notes.filterNot { it.key in filteredKeys },
            annotations = batch.annotations.filterNot { it.key in filteredKeys }
        )
    }

    fun safeCheckpoint(
        uncappedCheckpoint: Long,
        cap: Long?,
        floorLibraryVersion: Long
    ): Long = minOf(uncappedCheckpoint, cap ?: Long.MAX_VALUE)
        .coerceAtLeast(floorLibraryVersion)
}
