package io.github.lionelsy.zoteroreader.data.zotero

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * H1-01 range-coverage policy tests (red-newapi).
 *
 * References only the frozen pure-Kotlin policy surface (`RequestedKeyVersion`, `RangeKeyCoverage`,
 * `ResponseRecordSummary`, `RangeCoverageInput`, `RangeCoverageDecision`,
 * `ZoteroRangeCoveragePolicy`) and baseline DTOs; it does not compile against `061136c`.
 */
class ZoteroRangeCoveragePolicyTest {

    private fun requested(vararg entries: Pair<String, Long>): List<RequestedKeyVersion> =
        entries.map { (key, version) -> RequestedKeyVersion(key, version) }

    private fun itemRecord(key: String, version: Long, title: String = "Paper $key"): String =
        """{"key":"$key","version":$version,"data":{"key":"$key","version":$version,"itemType":"journalArticle","title":"$title"}}"""

    private fun noteRecord(key: String, version: Long, parent: String = "P"): String =
        """{"key":"$key","version":$version,"data":{"key":"$key","version":$version,"itemType":"note","parentItem":"$parent","note":"<p>x</p>"}}"""

    private fun batchOf(vararg records: String): ParsedItemsBatch =
        ZoteroJsonParser.parseItemsBatch(records.joinToString(prefix = "[", postfix = "]"))

    private fun decide(
        requested: List<RequestedKeyVersion>,
        summary: ResponseRecordSummary,
        failed: Set<String> = emptySet(),
        unid: Int = 0,
        prefetched: Map<String, Long> = emptyMap(),
        tombstone: Set<String> = emptySet(),
        persisted: Map<String, Long> = emptyMap(),
        legacy: Boolean = false,
        floor: Long = 0L
    ): RangeCoverageDecision {
        val input = RangeCoverageInput(
            requested = requested,
            responseRecords = summary,
            failedParseKeys = failed,
            unidentifiedFailureCount = unid,
            prefetchedVersions = prefetched,
            confirmedDeletedKeys = tombstone,
            persistedVersions = persisted,
            legacyNoContent = legacy
        )
        return ZoteroRangeCoveragePolicy.classify(input, floor)
    }

    private fun assertVerdict(
        decision: RangeCoverageDecision,
        key: String,
        expected: RangeKeyCoverage
    ) {
        assertEquals("verdict for $key", expected, decision.coverageOf(key))
    }

    @Test
    fun responseRecordSummaryCountsRecordsAcrossEntitiesAndFailedKeys() {
        val batch = batchOf(
            itemRecord("A", 12),
            itemRecord("A", 12),
            noteRecord("A", 12),
            itemRecord("B", 12)
        ).copy(
            failedParseKeys = listOf("C", "C"),
            failedParseVersions = mapOf("C" to 12L)
        )

        val summary = ZoteroRangeCoveragePolicy.responseRecordSummary(batch)

        assertEquals(mapOf("A" to 3, "B" to 1, "C" to 2), summary.recordCounts)
        assertEquals(setOf("A", "C"), summary.duplicateOrMixedKeys)
        assertEquals(listOf(12L, 12L, 12L), summary.versionsByKey["A"])
        assertEquals(12L, summary.maxVersion("A"))
        assertEquals(12L, summary.maxVersion("C"))
        assertEquals(12L, summary.maxVersion("B"))
    }

    @Test
    fun classifyMarksEachCoverageReasonDistinctly() {
        val summary = ZoteroRangeCoveragePolicy.responseRecordSummary(
            batchOf(itemRecord("A", 12), itemRecord("F", 12), itemRecord("F", 12))
        )

        val decision = decide(
            requested = requested(
                "A" to 12L, "B" to 12L, "C" to 12L, "D" to 12L,
                "E" to 12L, "F" to 12L, "G" to 12L
            ),
            summary = summary,
            failed = setOf("E"),
            unid = 0,
            prefetched = mapOf("B" to 12L),
            tombstone = setOf("D"),
            persisted = mapOf("C" to 12L),
            floor = 0L
        )

        assertVerdict(decision, "A", RangeKeyCoverage.RESPONSE_COVERED)
        assertVerdict(decision, "B", RangeKeyCoverage.PREFETCHED_COVERED)
        assertVerdict(decision, "C", RangeKeyCoverage.PERSISTED_COVERED)
        assertVerdict(decision, "D", RangeKeyCoverage.TOMBSTONE_CONFIRMED)
        assertVerdict(decision, "E", RangeKeyCoverage.PARSE_FAILED)
        assertVerdict(decision, "F", RangeKeyCoverage.DUPLICATE_OR_MIXED_RECORD)
        assertVerdict(decision, "G", RangeKeyCoverage.MISSING_FROM_RESPONSE)
        assertEquals(listOf("F", "G"), decision.actionableUncoveredKeys)
        assertEquals(setOf("G"), decision.missingKeys)
        assertEquals(setOf("F"), decision.duplicateOrMixedKeys)
        assertEquals(12L, decision.uncoveredMinVersion)
        assertEquals(11L, decision.uncoveredCap)
        assertTrue(decision.staleKeys.isEmpty())
        assertTrue(decision.deferredKeys.isEmpty())
    }

    @Test
    fun classifyPrioritizesDuplicateThenPrefetchedThenParseFailedThenResponse() {
        val summary = ZoteroRangeCoveragePolicy.responseRecordSummary(
            batchOf(itemRecord("A", 12), itemRecord("A", 12), itemRecord("D", 12))
        )

        val decision = decide(
            requested = requested("A" to 12L, "B" to 12L, "C" to 12L, "D" to 12L),
            summary = summary,
            failed = setOf("B", "C"),
            unid = 0,
            prefetched = mapOf("A" to 12L, "B" to 12L),
            tombstone = setOf("A"),
            persisted = mapOf("A" to 12L),
            floor = 0L
        )

        assertVerdict(decision, "A", RangeKeyCoverage.DUPLICATE_OR_MIXED_RECORD)
        assertVerdict(decision, "B", RangeKeyCoverage.PREFETCHED_COVERED)
        assertVerdict(decision, "C", RangeKeyCoverage.PARSE_FAILED)
        assertVerdict(decision, "D", RangeKeyCoverage.RESPONSE_COVERED)
        assertEquals(listOf("A"), decision.actionableUncoveredKeys)
        assertEquals(11L, decision.uncoveredCap)
        assertTrue(decision.staleKeys.isEmpty())
    }

    @Test
    fun classifyLegacyNoContentMarksAllKeysLegacyCovered() {
        val decision = decide(
            requested = requested("A" to 12L, "B" to 12L),
            summary = ZoteroRangeCoveragePolicy.responseRecordSummary(ParsedItemsBatch()),
            legacy = true,
            floor = 0L
        )

        assertVerdict(decision, "A", RangeKeyCoverage.LEGACY_NO_CONTENT)
        assertVerdict(decision, "B", RangeKeyCoverage.LEGACY_NO_CONTENT)
        assertTrue(decision.actionableUncoveredKeys.isEmpty())
        assertNull(decision.uncoveredCap)
        assertTrue(decision.staleKeys.isEmpty())
        assertTrue(decision.missingKeys.isEmpty())
        assertTrue(decision.duplicateOrMixedKeys.isEmpty())
        assertTrue(decision.deferredKeys.isEmpty())
    }

    @Test
    fun classifyStaleIsResponseVersionBelowExpectedIndependentOfVerdict() {
        val batch = batchOf(
            itemRecord("A", 11),
            itemRecord("B", 12),
            itemRecord("D", 11)
        ).copy(
            failedParseKeys = listOf("C"),
            failedParseVersions = mapOf("C" to 11L)
        )

        val decision = decide(
            requested = requested("A" to 12L, "B" to 12L, "C" to 12L, "D" to 12L),
            summary = ZoteroRangeCoveragePolicy.responseRecordSummary(batch),
            failed = setOf("C"),
            prefetched = mapOf("D" to 12L),
            floor = 0L
        )

        assertVerdict(decision, "A", RangeKeyCoverage.STALE_RESPONSE)
        assertVerdict(decision, "B", RangeKeyCoverage.RESPONSE_COVERED)
        assertVerdict(decision, "C", RangeKeyCoverage.PARSE_FAILED)
        assertVerdict(decision, "D", RangeKeyCoverage.PREFETCHED_COVERED)
        assertEquals(setOf("A", "C", "D"), decision.staleKeys)
        assertEquals(listOf("A"), decision.actionableUncoveredKeys)
        assertEquals(11L, decision.uncoveredCap)
        assertTrue(decision.missingKeys.isEmpty())
    }

    @Test
    fun classifyStaleAndMissingShareLowestCapButKeepDistinctVerdicts() {
        val decision = decide(
            requested = requested("A" to 12L, "B" to 14L, "C" to 20L),
            summary = ZoteroRangeCoveragePolicy.responseRecordSummary(
                batchOf(itemRecord("A", 11), itemRecord("C", 20))
            ),
            floor = 10L
        )

        assertVerdict(decision, "A", RangeKeyCoverage.STALE_RESPONSE)
        assertVerdict(decision, "B", RangeKeyCoverage.MISSING_FROM_RESPONSE)
        assertVerdict(decision, "C", RangeKeyCoverage.RESPONSE_COVERED)
        assertEquals(listOf("A", "B"), decision.actionableUncoveredKeys)
        assertEquals(12L, decision.uncoveredMinVersion)
        assertEquals(11L, decision.uncoveredCap)
        assertEquals(setOf("A"), decision.staleKeys)
        assertEquals(setOf("B"), decision.missingKeys)
    }

    @Test
    fun classifyCapsBelowLowestActionableUncoveredVersion() {
        val decision = decide(
            requested = requested("A" to 12L, "B" to 14L, "C" to 20L),
            summary = ZoteroRangeCoveragePolicy.responseRecordSummary(batchOf(itemRecord("A", 12))),
            floor = 5L
        )

        assertVerdict(decision, "B", RangeKeyCoverage.MISSING_FROM_RESPONSE)
        assertVerdict(decision, "C", RangeKeyCoverage.MISSING_FROM_RESPONSE)
        assertEquals(listOf("B", "C"), decision.actionableUncoveredKeys)
        assertEquals(14L, decision.uncoveredMinVersion)
        assertEquals(13L, decision.uncoveredCap)
        assertEquals(13L, ZoteroRangeCoveragePolicy.safeCheckpoint(20L, 13L, 5L))
    }

    @Test
    fun classifyActionableExcludesEntriesAtOrBelowFloorLibraryVersion() {
        val belowFloor = decide(
            requested = requested("A" to 10L, "B" to 11L, "C" to 12L),
            summary = ZoteroRangeCoveragePolicy.responseRecordSummary(ParsedItemsBatch()),
            floor = 11L
        )
        assertVerdict(belowFloor, "A", RangeKeyCoverage.MISSING_FROM_RESPONSE)
        assertVerdict(belowFloor, "B", RangeKeyCoverage.MISSING_FROM_RESPONSE)
        assertVerdict(belowFloor, "C", RangeKeyCoverage.MISSING_FROM_RESPONSE)
        assertEquals(listOf("C"), belowFloor.actionableUncoveredKeys)
        assertEquals(12L, belowFloor.uncoveredMinVersion)
        assertEquals(11L, belowFloor.uncoveredCap)
        assertEquals(11L, ZoteroRangeCoveragePolicy.safeCheckpoint(99L, 11L, 11L))

        val atFloor = decide(
            requested = requested("A" to 12L),
            summary = ZoteroRangeCoveragePolicy.responseRecordSummary(ParsedItemsBatch()),
            floor = 12L
        )
        assertTrue(atFloor.actionableUncoveredKeys.isEmpty())
        assertNull(atFloor.uncoveredCap)
        assertEquals(12L, ZoteroRangeCoveragePolicy.safeCheckpoint(12L, null, 12L))
    }

    @Test
    fun classifyDefersMissingOnlyWhenIdentifiedUnresolvedCountDoesNotExceedUnidentified() {
        val zeroUnid = decide(
            requested = requested("A" to 12L, "B" to 13L),
            summary = ZoteroRangeCoveragePolicy.responseRecordSummary(ParsedItemsBatch()),
            unid = 0
        )
        assertVerdict(zeroUnid, "A", RangeKeyCoverage.MISSING_FROM_RESPONSE)
        assertVerdict(zeroUnid, "B", RangeKeyCoverage.MISSING_FROM_RESPONSE)
        assertEquals(listOf("A", "B"), zeroUnid.actionableUncoveredKeys)
        assertEquals(11L, zeroUnid.uncoveredCap)

        val oneUnid = decide(
            requested = requested("A" to 12L, "B" to 13L),
            summary = ZoteroRangeCoveragePolicy.responseRecordSummary(ParsedItemsBatch()),
            unid = 1
        )
        assertVerdict(oneUnid, "A", RangeKeyCoverage.MISSING_FROM_RESPONSE)
        assertVerdict(oneUnid, "B", RangeKeyCoverage.MISSING_FROM_RESPONSE)
        assertEquals(listOf("A", "B"), oneUnid.actionableUncoveredKeys)
        assertEquals(11L, oneUnid.uncoveredCap)

        val twoUnid = decide(
            requested = requested("A" to 12L, "B" to 13L),
            summary = ZoteroRangeCoveragePolicy.responseRecordSummary(ParsedItemsBatch()),
            unid = 2
        )
        assertVerdict(twoUnid, "A", RangeKeyCoverage.UNIDENTIFIED_DEFERRED)
        assertVerdict(twoUnid, "B", RangeKeyCoverage.UNIDENTIFIED_DEFERRED)
        assertTrue(twoUnid.actionableUncoveredKeys.isEmpty())
        assertNull(twoUnid.uncoveredCap)
        assertTrue(twoUnid.missingKeys.isEmpty())
        assertEquals(setOf("A", "B"), twoUnid.deferredKeys)

        val staleAndMissing = decide(
            requested = requested("A" to 12L, "B" to 12L, "C" to 12L),
            summary = ZoteroRangeCoveragePolicy.responseRecordSummary(
                batchOf(itemRecord("A", 11), itemRecord("B", 12))
            ),
            unid = 1,
            floor = 0L
        )
        assertVerdict(staleAndMissing, "A", RangeKeyCoverage.STALE_RESPONSE)
        assertVerdict(staleAndMissing, "B", RangeKeyCoverage.RESPONSE_COVERED)
        assertVerdict(staleAndMissing, "C", RangeKeyCoverage.MISSING_FROM_RESPONSE)
        assertEquals(listOf("A", "C"), staleAndMissing.actionableUncoveredKeys)
        assertEquals(11L, staleAndMissing.uncoveredCap)
        assertEquals(setOf("A"), staleAndMissing.staleKeys)
        assertEquals(setOf("C"), staleAndMissing.missingKeys)
        assertTrue(staleAndMissing.deferredKeys.isEmpty())
    }

    @Test
    fun classifyNeverDefersStaleOrDuplicateEvenWhenUnidentifiedCoversUnresolved() {
        val stale = decide(
            requested = requested("A" to 12L),
            summary = ZoteroRangeCoveragePolicy.responseRecordSummary(batchOf(itemRecord("A", 11))),
            unid = 1
        )
        assertVerdict(stale, "A", RangeKeyCoverage.STALE_RESPONSE)
        assertEquals(listOf("A"), stale.actionableUncoveredKeys)
        assertEquals(11L, stale.uncoveredCap)
        assertTrue(stale.deferredKeys.isEmpty())

        val duplicate = decide(
            requested = requested("B" to 12L),
            summary = ZoteroRangeCoveragePolicy.responseRecordSummary(
                batchOf(itemRecord("B", 12), itemRecord("B", 12))
            ),
            unid = 1
        )
        assertVerdict(duplicate, "B", RangeKeyCoverage.DUPLICATE_OR_MIXED_RECORD)
        assertEquals(listOf("B"), duplicate.actionableUncoveredKeys)
        assertEquals(11L, duplicate.uncoveredCap)
        assertTrue(duplicate.deferredKeys.isEmpty())
    }

    @Test
    fun classifyHandlesDuplicateOrMixedRecordsAsUncoveredAtExpectedVersionNotResponseMinimum() {
        val mixedVersions = decide(
            requested = requested("A" to 12L),
            summary = ZoteroRangeCoveragePolicy.responseRecordSummary(
                batchOf(itemRecord("A", 12), itemRecord("A", 11))
            )
        )
        assertVerdict(mixedVersions, "A", RangeKeyCoverage.DUPLICATE_OR_MIXED_RECORD)
        assertEquals(setOf("A"), mixedVersions.staleKeys)
        assertEquals(setOf("A"), mixedVersions.duplicateOrMixedKeys)
        assertEquals(12L, mixedVersions.uncoveredMinVersion)
        assertEquals(11L, mixedVersions.uncoveredCap)
        assertEquals(listOf("A"), mixedVersions.actionableUncoveredKeys)

        val sameVersion = decide(
            requested = requested("B" to 12L),
            summary = ZoteroRangeCoveragePolicy.responseRecordSummary(
                batchOf(itemRecord("B", 12), itemRecord("B", 12))
            )
        )
        assertVerdict(sameVersion, "B", RangeKeyCoverage.DUPLICATE_OR_MIXED_RECORD)
        assertTrue(sameVersion.staleKeys.isEmpty())
        assertEquals(12L, sameVersion.uncoveredMinVersion)
        assertEquals(11L, sameVersion.uncoveredCap)

        val mixedEntities = decide(
            requested = requested("C" to 12L),
            summary = ZoteroRangeCoveragePolicy.responseRecordSummary(
                batchOf(itemRecord("C", 12), noteRecord("C", 12))
            )
        )
        assertVerdict(mixedEntities, "C", RangeKeyCoverage.DUPLICATE_OR_MIXED_RECORD)
        assertTrue(mixedEntities.staleKeys.isEmpty())
        assertEquals(11L, mixedEntities.uncoveredCap)
    }

    @Test
    fun classifyDuplicateMixedStaleKeysAreNotCoveredByPersistedOrPrefetchedOrTombstone() {
        val decision = decide(
            requested = requested("A" to 12L, "B" to 12L, "C" to 12L),
            summary = ZoteroRangeCoveragePolicy.responseRecordSummary(
                batchOf(itemRecord("A", 12), itemRecord("A", 12), itemRecord("B", 11))
            ),
            prefetched = mapOf("A" to 12L, "B" to 12L),
            tombstone = setOf("A", "B"),
            persisted = mapOf("A" to 12L, "B" to 12L, "C" to 12L),
            floor = 0L
        )

        assertVerdict(decision, "A", RangeKeyCoverage.DUPLICATE_OR_MIXED_RECORD)
        assertVerdict(decision, "B", RangeKeyCoverage.PREFETCHED_COVERED)
        assertVerdict(decision, "C", RangeKeyCoverage.PERSISTED_COVERED)
        assertEquals(setOf("B"), decision.staleKeys)
        assertEquals(listOf("A"), decision.actionableUncoveredKeys)
        assertEquals(12L, decision.uncoveredMinVersion)
        assertEquals(11L, decision.uncoveredCap)
    }

    @Test
    fun keysNeedingPersistedLookupSkipsCoveredAndQueriesOnlyMissingCandidates() {
        val summary = ZoteroRangeCoveragePolicy.responseRecordSummary(
            batchOf(
                itemRecord("A", 12),
                itemRecord("B", 12),
                itemRecord("B", 12),
                itemRecord("G", 11)
            ).copy(
                failedParseKeys = listOf("C"),
                failedParseVersions = mapOf("C" to 12L)
            )
        )
        val input = RangeCoverageInput(
            requested = requested(
                "A" to 12L, "B" to 12L, "C" to 12L, "D" to 12L,
                "E" to 12L, "F" to 12L, "G" to 12L
            ),
            responseRecords = summary,
            failedParseKeys = setOf("C"),
            unidentifiedFailureCount = 0,
            prefetchedVersions = mapOf("D" to 12L),
            confirmedDeletedKeys = setOf("E"),
            persistedVersions = emptyMap(),
            legacyNoContent = false
        )

        assertEquals(listOf("F"), ZoteroRangeCoveragePolicy.keysNeedingPersistedLookup(input))
        assertEquals(
            emptyList<String>(),
            ZoteroRangeCoveragePolicy.keysNeedingPersistedLookup(input.copy(legacyNoContent = true))
        )
    }

    @Test
    fun filterStaleEntitiesRemovesWholeKeyFromEveryList() {
        val batch = batchOf(
            """{"key":"A","version":12,"data":{"key":"A","version":12,"itemType":"journalArticle","title":"Paper A","collections":["C1"],"tags":[{"tag":"tagA"}]}}""",
            itemRecord("B", 12),
            noteRecord("A", 12),
            """{"key":"A","version":12,"data":{"key":"A","version":12,"itemType":"attachment","linkMode":"imported_file","filename":"a.pdf","contentType":"application/pdf"}}""",
            """{"key":"A","version":12,"data":{"key":"A","version":12,"itemType":"annotation","parentItem":"B","annotationType":"highlight","annotationText":"hi"}}"""
        )

        assertTrue(batch.items.any { it.key == "A" })
        assertTrue(batch.items.any { it.key == "B" })
        assertTrue(batch.notes.any { it.key == "A" })
        assertTrue(batch.attachments.any { it.key == "A" })
        assertTrue(batch.annotations.any { it.key == "A" })
        assertTrue(batch.itemKeysForRelations.contains("A"))
        assertTrue(batch.collectionRefs.any { it.itemKey == "A" && it.collectionKey == "C1" })
        assertTrue(batch.tags.any { it.itemKey == "A" && it.tag == "tagA" })

        val filteredA = ZoteroRangeCoveragePolicy.filterStaleEntities(batch, setOf("A"))
        assertFalse(filteredA.items.any { it.key == "A" })
        assertTrue(filteredA.items.any { it.key == "B" })
        assertTrue(filteredA.notes.none { it.key == "A" })
        assertTrue(filteredA.attachments.none { it.key == "A" })
        assertTrue(filteredA.annotations.none { it.key == "A" })
        assertFalse(filteredA.itemKeysForRelations.contains("A"))
        assertTrue(filteredA.collectionRefs.isEmpty())
        assertTrue(filteredA.tags.isEmpty())

        val filteredB = ZoteroRangeCoveragePolicy.filterStaleEntities(batch, emptySet(), setOf("B"))
        assertFalse(filteredB.items.any { it.key == "B" })
        assertTrue(filteredB.items.any { it.key == "A" })
        assertTrue(filteredB.notes.any { it.key == "A" })
        assertTrue(filteredB.attachments.any { it.key == "A" })
        assertTrue(filteredB.annotations.any { it.key == "A" })
        assertFalse(filteredB.itemKeysForRelations.contains("B"))
        assertTrue(filteredB.itemKeysForRelations.contains("A"))
        assertTrue(filteredB.collectionRefs.any { it.itemKey == "A" && it.collectionKey == "C1" })
        assertTrue(filteredB.tags.any { it.itemKey == "A" && it.tag == "tagA" })

        assertSame(batch, ZoteroRangeCoveragePolicy.filterStaleEntities(batch, emptySet(), emptySet()))
    }

    @Test
    fun safeCheckpointNeverCrossesCapOrFloor() {
        assertEquals(11L, ZoteroRangeCoveragePolicy.safeCheckpoint(20L, 11L, 5L))
        assertEquals(8L, ZoteroRangeCoveragePolicy.safeCheckpoint(8L, 11L, 5L))
        assertEquals(5L, ZoteroRangeCoveragePolicy.safeCheckpoint(3L, 11L, 5L))
        assertEquals(20L, ZoteroRangeCoveragePolicy.safeCheckpoint(20L, null, 5L))
        assertEquals(5L, ZoteroRangeCoveragePolicy.safeCheckpoint(3L, null, 5L))
        assertEquals(11L, ZoteroRangeCoveragePolicy.safeCheckpoint(11L, 11L, 11L))
        assertEquals(5L, ZoteroRangeCoveragePolicy.safeCheckpoint(20L, 2L, 5L))
        assertEquals(5L, ZoteroRangeCoveragePolicy.safeCheckpoint(3L, 2L, 5L))
    }

    @Test
    fun classifyDuplicateKeyWithFailedRecordDoesNotDeferMissingLowerKey() {
        val decision = decide(
            requested = requested("B" to 10L, "A" to 12L),
            summary = ZoteroRangeCoveragePolicy.responseRecordSummary(
                batchOf("{}", itemRecord("A", 12), """{"key":"A","version":12}""")
            ),
            unid = 1,
            floor = 0L
        )

        assertVerdict(decision, "B", RangeKeyCoverage.MISSING_FROM_RESPONSE)
        assertVerdict(decision, "A", RangeKeyCoverage.DUPLICATE_OR_MIXED_RECORD)
        assertEquals(setOf("B"), decision.missingKeys)
        assertEquals(setOf("A"), decision.duplicateOrMixedKeys)
        assertEquals(setOf("A", "B"), decision.unresolvedKeys)
        assertTrue(decision.deferredKeys.isEmpty())
        assertEquals(listOf("B", "A"), decision.actionableUncoveredKeys)
        assertEquals(10L, decision.uncoveredMinVersion)
        assertEquals(9L, decision.uncoveredCap)
        assertTrue(decision.suppressSyntheticFailureCap)
    }

    @Test
    fun classifyDuplicateKeyIsNotResolvedByPersistedVersion() {
        val decision = decide(
            requested = requested("B" to 10L, "A" to 12L),
            summary = ZoteroRangeCoveragePolicy.responseRecordSummary(
                batchOf("{}", itemRecord("A", 12), itemRecord("A", 12))
            ),
            unid = 1,
            persisted = mapOf("A" to 12L),
            floor = 0L
        )

        assertVerdict(decision, "B", RangeKeyCoverage.MISSING_FROM_RESPONSE)
        assertVerdict(decision, "A", RangeKeyCoverage.DUPLICATE_OR_MIXED_RECORD)
        assertEquals(setOf("A", "B"), decision.unresolvedKeys)
        assertTrue(decision.deferredKeys.isEmpty())
        assertEquals(9L, decision.uncoveredCap)
        assertTrue(decision.suppressSyntheticFailureCap)
        assertTrue(decision.staleKeys.isEmpty())
    }

    @Test
    fun classifyDuplicateKeyIsNotResolvedByPrefetchedVersion() {
        val decision = decide(
            requested = requested("B" to 10L, "A" to 12L),
            summary = ZoteroRangeCoveragePolicy.responseRecordSummary(
                batchOf("{}", itemRecord("A", 12), itemRecord("A", 12))
            ),
            unid = 1,
            prefetched = mapOf("A" to 12L),
            floor = 0L
        )

        assertVerdict(decision, "B", RangeKeyCoverage.MISSING_FROM_RESPONSE)
        assertVerdict(decision, "A", RangeKeyCoverage.DUPLICATE_OR_MIXED_RECORD)
        assertEquals(setOf("A", "B"), decision.unresolvedKeys)
        assertTrue(decision.deferredKeys.isEmpty())
        assertEquals(9L, decision.uncoveredCap)
        assertTrue(decision.suppressSyntheticFailureCap)
    }

    @Test
    fun classifyDuplicateKeyIsNotResolvedByConfirmedTombstone() {
        val decision = decide(
            requested = requested("B" to 10L, "A" to 12L),
            summary = ZoteroRangeCoveragePolicy.responseRecordSummary(
                batchOf("{}", itemRecord("A", 12), itemRecord("A", 12))
            ),
            unid = 1,
            tombstone = setOf("A"),
            floor = 0L
        )

        assertVerdict(decision, "B", RangeKeyCoverage.MISSING_FROM_RESPONSE)
        assertVerdict(decision, "A", RangeKeyCoverage.DUPLICATE_OR_MIXED_RECORD)
        assertEquals(setOf("A", "B"), decision.unresolvedKeys)
        assertTrue(decision.deferredKeys.isEmpty())
        assertEquals(9L, decision.uncoveredCap)
        assertTrue(decision.suppressSyntheticFailureCap)
    }
}
