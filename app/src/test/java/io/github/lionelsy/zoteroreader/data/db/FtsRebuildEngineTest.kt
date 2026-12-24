package io.github.lionelsy.zoteroreader.data.db

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Green-phase behaviour tests for the P1-6 paged FTS rebuild engine (`FtsRebuildEngine.kt`):
 * full rebuild paging/batching, the `(parentItemKey BINARY, rowId)` strictly-advancing notes
 * guard, the bounded notes builder, the incremental paths and the normalized incremental path.
 *
 * Callback stubs record sizes and order; every upper bound is asserted with the literal
 * 100 / 25 / 32 / 200 / 500 (never by reading a production constant).
 */
class FtsRebuildEngineTest {

    @Test
    fun emptyLibrary_deleteAllFtsIsFirstAndOnlyCall() = runBlocking {
        val order = mutableListOf<String>()
        val firstPageLimits = mutableListOf<Int>()
        var afterKeyCalls = 0
        var tagCalls = 0
        var notesCalls = 0
        var insertCalls = 0

        rebuildFtsIndexInPages(
            fetchFirstPage = { limit ->
                order += "fetchFirstPage"
                firstPageLimits += limit
                emptyList()
            },
            fetchAfterKeyPage = { _, _ -> afterKeyCalls++; emptyList() },
            fetchTags = { tagCalls++; emptyList() },
            fetchNotesPage = { notesCalls++; emptyList() },
            insertEntries = { insertCalls++ },
            deleteAllFts = { order += "deleteAllFts" }
        )

        assertEquals(listOf("deleteAllFts", "fetchFirstPage"), order)
        assertEquals(1, order.count { it == "deleteAllFts" })
        assertEquals(listOf(100), firstPageLimits)
        assertEquals(0, afterKeyCalls)
        assertEquals(0, tagCalls)
        assertEquals(0, notesCalls)
        assertEquals(0, insertCalls)
    }

    @Test
    fun smallPage_under25_fetchesTagsNotesAndInsertsOnce() = runBlocking {
        val items = listOf(sourceRow("K1"), sourceRow("K2"), sourceRow("K3"))
        val allTags = listOf(
            ItemTagEntity("K1", "alpha"),
            ItemTagEntity("K1", "beta"),
            ItemTagEntity("K2", "gamma")
        )
        val notes = listOf(
            NoteFtsSourceRow("K1", "n1", "body one"),
            NoteFtsSourceRow("K2", "n2", "body two"),
            NoteFtsSourceRow("K3", "", "")
        )
        val order = mutableListOf<String>()
        val firstLimits = mutableListOf<Int>()
        var afterKeyCalls = 0
        val tagKeyLists = mutableListOf<List<String>>()
        val notesRequests = mutableListOf<FtsNotesPageRequest>()
        val insertedBatches = mutableListOf<List<ItemFtsEntity>>()

        rebuildFtsIndexInPages(
            fetchFirstPage = { limit -> order += "firstPage"; firstLimits += limit; items },
            fetchAfterKeyPage = { _, _ ->
                afterKeyCalls++
                fail("page is short, no continuation expected")
                emptyList()
            },
            fetchTags = { keys ->
                order += "fetchTags"
                tagKeyLists += keys.toList()
                allTags.filter { it.itemKey in keys }
            },
            fetchNotesPage = { request ->
                order += "fetchNotesPage"
                notesRequests += request
                listOf(
                    NoteFtsPageRow("K1", "n1", "body one", 1L),
                    NoteFtsPageRow("K2", "n2", "body two", 2L),
                    NoteFtsPageRow("K3", "", "", 3L)
                )
            },
            insertEntries = { entries ->
                order += "insertEntries"
                insertedBatches += entries.toList()
            },
            deleteAllFts = { order += "deleteAllFts" }
        )

        assertEquals("deleteAllFts", order.first())
        assertEquals(listOf(100), firstLimits)
        assertEquals(0, afterKeyCalls)
        assertEquals(listOf(listOf("K1", "K2", "K3")), tagKeyLists)
        assertEquals(1, notesRequests.size)
        val request = notesRequests.single()
        assertEquals(listOf("K1", "K2", "K3"), request.parentItemKeys)
        assertEquals(32, request.limit)
        assertEquals(0, request.offset)
        assertEquals("", request.afterParentKey)
        assertEquals(Long.MIN_VALUE, request.afterRowId)
        assertEquals(1, insertedBatches.size)
        val inserted = insertedBatches.single()
        assertEquals(listOf("K1", "K2", "K3"), inserted.map { it.itemKey })
        val expected = legacyBuildExpectedEntries(items, allTags, notes, truncateInputs = false)
        assertFtsEntriesEqualByKey(expected, inserted)
        val k1 = inserted.first { it.itemKey == "K1" }
        assertEquals("alpha beta", k1.tagsText)
        assertEquals("n1 body one", k1.notesText)
        assertEquals("Ada Lovelace Lovelace, Ada", k1.creatorsText)
    }

    @Test
    fun hundredItems_splitsFourBatchesOf25_andFetchesEmptyTailPage() = runBlocking {
        val items = (0 until 100).map { sourceRow("ITEM%03d".format(it)) }
        val order = mutableListOf<String>()
        val firstLimits = mutableListOf<Int>()
        var firstPageCount = 0
        val afterKeyCalls = mutableListOf<Pair<String, Int>>()
        val tagKeyLists = mutableListOf<List<String>>()
        val notesParentLists = mutableListOf<List<String>>()
        val insertSizes = mutableListOf<Int>()
        val inserted = mutableListOf<ItemFtsEntity>()

        rebuildFtsIndexInPages(
            fetchFirstPage = { limit ->
                order += "firstPage"
                firstPageCount++
                firstLimits += limit
                items
            },
            fetchAfterKeyPage = { afterKey, limit ->
                order += "afterKey"
                afterKeyCalls += afterKey to limit
                emptyList()
            },
            fetchTags = { keys -> tagKeyLists += keys.toList(); emptyList() },
            fetchNotesPage = { request -> notesParentLists += request.parentItemKeys.toList(); emptyList() },
            insertEntries = { entries -> insertSizes += entries.size; inserted += entries },
            deleteAllFts = { order += "deleteAllFts" }
        )

        assertEquals("deleteAllFts", order.first())
        assertEquals(1, firstPageCount)
        assertEquals(listOf(100), firstLimits)
        assertEquals(listOf("ITEM099" to 100), afterKeyCalls)
        assertEquals(listOf(25, 25, 25, 25), tagKeyLists.map { it.size })
        assertTrue("tags keys must be <=25", tagKeyLists.all { it.size <= 25 })
        assertEquals(listOf(25, 25, 25, 25), notesParentLists.map { it.size })
        assertTrue("notes parents must be <=25", notesParentLists.all { it.size <= 25 })
        assertEquals(listOf(25, 25, 25, 25), insertSizes)
        assertTrue("insert batch must be <=25", insertSizes.all { it <= 25 })
        assertEquals(4, insertSizes.size)
        assertEquals(100, inserted.size)
        assertEquals(100, inserted.map { it.itemKey }.distinct().size)
        val expected = legacyBuildExpectedEntries(items, emptyList(), emptyList(), truncateInputs = false)
        assertFtsEntriesEqualByKey(expected, inserted)
    }

    @Test
    fun exactMultiplesAndTails_pageCounts() = runBlocking {
        data class Expected(val pages: Int, val batches: Int, val afterKeys: List<String>)
        val cases = listOf(
            0 to Expected(1, 0, emptyList()),
            1 to Expected(1, 1, emptyList()),
            25 to Expected(1, 1, emptyList()),
            100 to Expected(2, 4, listOf("K0099")),
            101 to Expected(2, 5, listOf("K0099")),
            150 to Expected(2, 6, listOf("K0099")),
            200 to Expected(3, 8, listOf("K0099", "K0199")),
            250 to Expected(3, 10, listOf("K0099", "K0199"))
        )
        for ((count, expected) in cases) {
            val items = (0 until count).map { sourceRow("K%04d".format(it)) }
            val pageCalls = mutableListOf<String>()
            val afterKeys = mutableListOf<String>()
            val insertSizes = mutableListOf<Int>()
            var insertedTotal = 0

            rebuildFtsIndexInPages(
                fetchFirstPage = { limit ->
                    pageCalls += "first:$limit"
                    items.take(limit)
                },
                fetchAfterKeyPage = { afterKey, limit ->
                    pageCalls += "after:$limit"
                    afterKeys += afterKey
                    items.filter { compareSqliteBinary(it.key, afterKey) > 0 }.take(limit)
                },
                fetchTags = { keys ->
                    if (keys.size > 25) fail("tags batch exceeds 25")
                    emptyList()
                },
                fetchNotesPage = { request ->
                    if (request.parentItemKeys.size > 25) fail("notes parents exceed 25")
                    emptyList()
                },
                insertEntries = { entries ->
                    if (entries.size > 25) fail("insert batch exceeds 25")
                    insertSizes += entries.size
                    insertedTotal += entries.size
                },
                deleteAllFts = {}
            )

            assertEquals("N=$count page calls", expected.pages, pageCalls.size)
            assertEquals("N=$count first page limit", listOf("first:100"), pageCalls.take(1))
            assertEquals("N=$count afterKey chain", expected.afterKeys, afterKeys)
            assertEquals("N=$count insert calls", expected.batches, insertSizes.size)
            assertEquals("N=$count insert total", count, insertedTotal)
            assertTrue("N=$count max insert <=25", insertSizes.all { it <= 25 })
        }
    }

    @Test
    fun outOfOrderDuplicateOrStalledPage_throws() = runBlocking {
        suspend fun rejectedBeforeBatches(
            firstPage: (Int) -> List<ItemFtsSourceRow>,
            messagePart: String
        ) {
            var deletes = 0
            var tags = 0
            var notes = 0
            var inserts = 0
            expectIae(messagePart) {
                rebuildFtsIndexInPages(
                    fetchFirstPage = { limit -> firstPage(limit) },
                    fetchAfterKeyPage = { _, _ -> emptyList() },
                    fetchTags = { tags++; emptyList() },
                    fetchNotesPage = { notes++; emptyList() },
                    insertEntries = { inserts++ },
                    deleteAllFts = { deletes++ }
                )
            }
            assertEquals("deleteAllFts is still the first call", 1, deletes)
            assertEquals("tags must not run for a rejected page", 0, tags)
            assertEquals("notes must not run for a rejected page", 0, notes)
            assertEquals("insert must not run for a rejected page", 0, inserts)
        }

        // Reversed page order.
        rejectedBeforeBatches(
            firstPage = { listOf(sourceRow("K2"), sourceRow("K1")) },
            messagePart = "item page is not strictly increasing: K2 then K1"
        )
        // Duplicate key inside a page.
        rejectedBeforeBatches(
            firstPage = { listOf(sourceRow("K1"), sourceRow("K1")) },
            messagePart = "item page is not strictly increasing: K1 then K1"
        )
        // Page larger than pageSize.
        rejectedBeforeBatches(
            firstPage = { (0 until 101).map { sourceRow("K%03d".format(it)) } },
            messagePart = "item page exceeds pageSize: 101"
        )

        // The first full page is valid and processed (4 batches); the next page stalls or goes back.
        val firstHundred = (0 until 100).map { sourceRow("K%04d".format(it)) }
        for ((badSecondKey, expectedMessage) in listOf(
            "K0099" to "item page did not advance past K0099: K0099",
            "A000" to "item page did not advance past K0099: A000"
        )) {
            var deletes = 0
            var exactKeyInserts = 0
            expectIae(expectedMessage) {
                rebuildFtsIndexInPages(
                    fetchFirstPage = { firstHundred },
                    fetchAfterKeyPage = { _, _ -> listOf(sourceRow(badSecondKey)) },
                    fetchTags = { emptyList() },
                    fetchNotesPage = { emptyList() },
                    insertEntries = { entries -> exactKeyInserts += entries.size },
                    deleteAllFts = { deletes++ }
                )
            }
            assertEquals(1, deletes)
            assertEquals("only the valid first page may be inserted", 100, exactKeyInserts)
        }
    }

    @Test
    fun compareSqliteBinary_matchesSqliteOrderAndDiffersFromKotlinAtAstral() = runBlocking {
        assertTrue(compareSqliteBinary("Z", "a") < 0)
        assertTrue(compareSqliteBinary("é", "Z") > 0)
        assertTrue(compareSqliteBinary("\uE000", "\uD83D\uDE00") < 0)
        assertTrue(compareSqliteBinary("\uD83D\uDE00", "\uE000") > 0)
        assertTrue("Kotlin UTF-16 order must differ", "\uE000".compareTo("\uD83D\uDE00") > 0)
        assertEquals(0, compareSqliteBinary("A", "A"))
        assertTrue(compareSqliteBinary("A", "A0") < 0)

        val corpus = specialKeys + listOf("A1", "a'", "\u00e9", "Z0")
        for (a in corpus) {
            for (b in corpus) {
                assertEquals(
                    "BINARY compare of [$a] vs [$b]",
                    legacyCompareSqliteBinary(a, b),
                    compareSqliteBinary(a, b)
                )
            }
        }
        val astralKeys = listOf("Z", "a", "é", "\uE000", "\uD83D\uDE00")
        val binaryOrder = astralKeys.sortedWith(Comparator { a, b -> compareSqliteBinary(a, b) })
        assertEquals(listOf("Z", "a", "é", "\uE000", "\uD83D\uDE00"), binaryOrder)
        assertEquals(
            "Kotlin sorts the astral emoji before U+E000",
            listOf("Z", "a", "é", "\uD83D\uDE00", "\uE000"),
            astralKeys.sorted()
        )

        // A page in SQLite BINARY order passes the strict-increasing guard.
        val binaryItems = binaryOrder.map { sourceRow(it) }
        val inserted = mutableListOf<ItemFtsEntity>()
        rebuildFtsIndexInPages(
            pageSize = 10,
            fetchFirstPage = { binaryItems },
            fetchAfterKeyPage = { _, _ -> emptyList() },
            fetchTags = { emptyList() },
            fetchNotesPage = { emptyList() },
            insertEntries = { inserted += it },
            deleteAllFts = {}
        )
        assertEquals(5, inserted.size)

        // The same keys in Kotlin UTF-16 order are rejected.
        val kotlinItems = astralKeys.sorted().map { sourceRow(it) }
        expectIae("item page is not strictly increasing: \uD83D\uDE00 then \uE000") {
            rebuildFtsIndexInPages(
                pageSize = 10,
                fetchFirstPage = { kotlinItems },
                fetchAfterKeyPage = { _, _ -> emptyList() },
                fetchTags = { emptyList() },
                fetchNotesPage = { emptyList() },
                insertEntries = {},
                deleteAllFts = {}
            )
        }
        Unit
    }

    @Test
    fun collector_globalOffsetAcrossParentsAndTerminalPruning() = runBlocking {
        // P1: 5 notes of 10,000 chars; closes during the 4th, the 5th never contributes.
        val p1Rows = (1..5).map { i ->
            NoteFtsPageRow("P1", "", if (i == 5) "SHOULD_NOT_APPEAR" else "A".repeat(10_000), i.toLong())
        }
        // P2: 35 short notes, complete.
        val p2Rows = (1..35).map { i -> NoteFtsPageRow("P2", "", "b%02d".format(i), (5 + i).toLong()) }
        val allRows = p1Rows + p2Rows
        val requests = mutableListOf<FtsNotesPageRequest>()
        val text = collectBoundedFtsNotesText(
            parentItemKeys = listOf("P1", "P2"),
            fetchNotesPage = { request ->
                requests += request
                allRows.drop(request.offset).take(request.limit)
            }
        )

        assertEquals(listOf(0, 32), requests.map { it.offset })
        assertEquals(listOf(32, 32), requests.map { it.limit })
        assertEquals(listOf("P1", "P2"), requests[0].parentItemKeys)
        assertEquals("", requests[0].afterParentKey)
        assertEquals(Long.MIN_VALUE, requests[0].afterRowId)
        assertEquals("P2", requests[1].afterParentKey)
        assertEquals("last row of page 1 must become the cursor", p2Rows[26].rowId, requests[1].afterRowId)
        assertEquals(listOf("P1", "P2"), text.keys.toList())

        val p1Text = text.getValue("P1")
        assertEquals(32_000, p1Text.codePointCount(0, p1Text.length))
        assertEquals(legacyBoundedFtsNotesText(p1Rows.map { it.title to it.plainText }), p1Text)
        assertFalse("notes after close must be ignored", p1Text.contains("SHOULD"))

        val p2Text = text.getValue("P2")
        assertEquals(legacyBoundedFtsNotesText(p2Rows.map { it.title to it.plainText }), p2Text)
        assertTrue("P2 must be complete", p2Text.contains("b35"))

        // All parents closed after page 1 -> no further page is requested.
        val p0Rows = (1..64).map { i -> NoteFtsPageRow("P0", "", "C".repeat(20_000), i.toLong()) }
        val terminalRequests = mutableListOf<FtsNotesPageRequest>()
        val terminalText = collectBoundedFtsNotesText(
            parentItemKeys = listOf("P0"),
            fetchNotesPage = { request ->
                terminalRequests += request
                p0Rows.drop(request.offset).take(request.limit)
            }
        )
        assertEquals("all parents terminal after the first page", 1, terminalRequests.size)
        assertEquals(0, terminalRequests.single().offset)
        assertEquals(32, terminalRequests.single().limit)
        val p0Text = terminalText.getValue("P0")
        assertEquals(32_000, p0Text.codePointCount(0, p0Text.length))
        assertEquals(legacyBoundedFtsNotesText(p0Rows.map { it.title to it.plainText }), p0Text)
    }

    @Test
    fun collector_rejectsMoreThan25ParentsAndDuplicateOrInvalidPage() = runBlocking {
        val noPages: suspend (FtsNotesPageRequest) -> List<NoteFtsPageRow> = {
            fail("fetch must not be called")
            emptyList()
        }
        expectIae("notes parent batch exceeds 25: 26") {
            collectBoundedFtsNotesText(parentItemKeys = (1..26).map { "P%02d".format(it) }, fetchNotesPage = noPages)
        }
        expectIae("duplicate parent keys") {
            collectBoundedFtsNotesText(parentItemKeys = listOf("P1", "P1"), fetchNotesPage = noPages)
        }
        expectIae("notes page exceeds limit: 33") {
            collectBoundedFtsNotesText(parentItemKeys = listOf("P0"), fetchNotesPage = {
                (1L..33L).map { NoteFtsPageRow("P0", "", "x", it) }
            })
        }
        expectIae("notes page returned a parent outside the batch: P2") {
            collectBoundedFtsNotesText(parentItemKeys = listOf("P1"), fetchNotesPage = {
                listOf(NoteFtsPageRow("P2", "", "x", 1L))
            })
        }
        expectIae("notes page row has an invalid parent: null") {
            collectBoundedFtsNotesText(parentItemKeys = listOf("P1"), fetchNotesPage = {
                listOf(NoteFtsPageRow(null, "", "x", 1L))
            })
        }
        expectIae("notes page row has an invalid parent:   ") {
            collectBoundedFtsNotesText(parentItemKeys = listOf("P1"), fetchNotesPage = {
                listOf(NoteFtsPageRow("  ", "", "x", 1L))
            })
        }
        for (badRowId in listOf(0L, -1L)) {
            expectIae("notes page row has non-positive rowId: $badRowId") {
                collectBoundedFtsNotesText(parentItemKeys = listOf("P0"), fetchNotesPage = {
                    listOf(NoteFtsPageRow("P0", "", "x", badRowId))
                })
            }
        }
        expectIae("notes page rows are not strictly increasing: (P0, 5) then (P0, 5)") {
            collectBoundedFtsNotesText(parentItemKeys = listOf("P0"), fetchNotesPage = {
                listOf(NoteFtsPageRow("P0", "", "a", 5L), NoteFtsPageRow("P0", "", "b", 5L))
            })
        }
        expectIae("notes page rows are not strictly increasing: (P0, 5) then (P0, 4)") {
            collectBoundedFtsNotesText(parentItemKeys = listOf("P0"), fetchNotesPage = {
                listOf(NoteFtsPageRow("P0", "", "a", 5L), NoteFtsPageRow("P0", "", "b", 4L))
            })
        }
        expectIae("notes page rows are not strictly increasing: (P2, 1) then (P1, 2)") {
            collectBoundedFtsNotesText(parentItemKeys = listOf("P1", "P2"), fetchNotesPage = {
                listOf(NoteFtsPageRow("P2", "", "a", 1L), NoteFtsPageRow("P1", "", "b", 2L))
            })
        }

        // Page tail not strictly greater than the request cursor.
        var stalledFetches = 0
        expectIae("FTS notes page did not advance") {
            collectBoundedFtsNotesText(parentItemKeys = listOf("P0"), fetchNotesPage = { request ->
                stalledFetches++
                val last = minOf(request.offset + 32, 32)
                (1..last).map { NoteFtsPageRow("P0", "", "x", it.toLong()) }
            })
        }
        assertEquals(2, stalledFetches)
    }

    @Test
    fun collector_keysetStrictAdvanceGuard() = runBlocking {
        fun rows(count: Int, parent: String = "P0", startRowId: Long = 1L, text: String = "x"): List<NoteFtsPageRow> =
            (0 until count).map { i -> NoteFtsPageRow(parent, "", text, startRowId + i) }

        // The initial request carries the sentinel cursor ("", Long.MIN_VALUE); any positive rowId passes.
        val initialRequests = mutableListOf<FtsNotesPageRequest>()
        val initial = collectBoundedFtsNotesText(
            parentItemKeys = listOf("P0"),
            fetchNotesPage = { request ->
                initialRequests += request
                if (request.offset == 0) listOf(NoteFtsPageRow("P0", "", "a", 1L)) else emptyList()
            }
        )
        assertEquals(
            FtsNotesPageRequest(listOf("P0"), 32, 0, "", Long.MIN_VALUE),
            initialRequests.first()
        )
        assertEquals("a", initial.getValue("P0"))

        // Same parent, next page rowId larger (33 > 32) passes and updates the cursor.
        val largerRequests = mutableListOf<FtsNotesPageRequest>()
        val larger = collectBoundedFtsNotesText(
            parentItemKeys = listOf("P0"),
            fetchNotesPage = { request ->
                largerRequests += request
                when (request.offset) {
                    0 -> rows(32, startRowId = 1L)
                    32 -> listOf(NoteFtsPageRow("P0", "", "x", 33L))
                    else -> emptyList()
                }
            }
        )
        assertEquals(2, largerRequests.size)
        assertEquals("", largerRequests[0].afterParentKey)
        assertEquals(Long.MIN_VALUE, largerRequests[0].afterRowId)
        assertEquals("P0", largerRequests[1].afterParentKey)
        assertEquals(32L, largerRequests[1].afterRowId)
        assertEquals(33, larger.getValue("P0").split(' ').size)

        // Same parent, next page rowId equal or smaller: the page tail does not advance.
        for (badRowId in listOf(32L, 31L)) {
            expectIae("FTS notes page did not advance") {
                collectBoundedFtsNotesText(parentItemKeys = listOf("P0"), fetchNotesPage = { request ->
                    if (request.offset == 0) rows(32, startRowId = 1L)
                    else listOf(NoteFtsPageRow("P0", "", "x", badRowId))
                })
            }
        }

        // Next page parent BINARY greater ("P1" > "P0"), any positive rowId: passes.
        val greaterParent = collectBoundedFtsNotesText(
            parentItemKeys = listOf("P0", "P1"),
            fetchNotesPage = { request ->
                when (request.offset) {
                    0 -> rows(32, parent = "P0", startRowId = 1L)
                    32 -> listOf(NoteFtsPageRow("P1", "", "y", 1L))
                    else -> emptyList()
                }
            }
        )
        assertEquals(legacyBoundedFtsNotesText(List(32) { "" to "x" }), greaterParent.getValue("P0"))
        assertEquals("y", greaterParent.getValue("P1"))

        // Next page parent BINARY smaller ("A" < "P0"): the first row goes backwards.
        expectIae("FTS notes page did not advance") {
            collectBoundedFtsNotesText(parentItemKeys = listOf("P0", "A"), fetchNotesPage = { request ->
                if (request.offset == 0) rows(32, parent = "P0", startRowId = 1L)
                else listOf(NoteFtsPageRow("A", "", "y", 1L))
            })
        }

        // Overlapping prefix page: internally increasing, a short page (31 < 32) whose tail is past
        // the cursor (55 > 32). The old tail-only guard would accept it, stop on the short page and
        // return without error; the first row (25 <= 32) must be rejected instead.
        expectIae("FTS notes page did not advance") {
            collectBoundedFtsNotesText(parentItemKeys = listOf("P0"), fetchNotesPage = { request ->
                if (request.offset == 0) rows(32, startRowId = 1L)
                else rows(31, startRowId = 25L)
            })
        }

        // Overlapping prefix page across parents: first row parent "A" < cursor "P0" while the
        // tail row ("P0", 40) is past the cursor; only the first-row guard rejects it.
        expectIae("FTS notes page did not advance") {
            collectBoundedFtsNotesText(parentItemKeys = listOf("P0", "A"), fetchNotesPage = { request ->
                if (request.offset == 0) rows(32, parent = "P0", startRowId = 1L)
                else listOf(
                    NoteFtsPageRow("A", "", "y", 50L),
                    NoteFtsPageRow("P0", "", "x", 40L)
                )
            })
        }

        // Mixed parents inside one page: cross-parent BINARY increasing, same-parent rowId increasing.
        val mixed = collectBoundedFtsNotesText(
            parentItemKeys = listOf("A", "B"),
            fetchNotesPage = {
                listOf(
                    NoteFtsPageRow("A", "", "a1", 1L),
                    NoteFtsPageRow("A", "", "a2", 5L),
                    NoteFtsPageRow("B", "", "b1", 2L),
                    NoteFtsPageRow("B", "", "b2", 7L)
                )
            }
        )
        assertEquals("a1 a2", mixed.getValue("A"))
        assertEquals("b1 b2", mixed.getValue("B"))
        expectIae("notes page rows are not strictly increasing: (B, 2) then (A, 3)") {
            collectBoundedFtsNotesText(parentItemKeys = listOf("A", "B"), fetchNotesPage = {
                listOf(
                    NoteFtsPageRow("A", "", "a", 1L),
                    NoteFtsPageRow("B", "", "b", 2L),
                    NoteFtsPageRow("A", "", "c", 3L)
                )
            })
        }

        // Offset and keyset modes share the same guard and yield the same output on one fixture.
        val fixture = buildList {
            addAll(rows(32, parent = "P0", startRowId = 1L, text = "p0"))
            addAll(rows(10, parent = "P1", startRowId = 33L, text = "p1"))
        }
        val offsetRequests = mutableListOf<FtsNotesPageRequest>()
        val offsetResult = collectBoundedFtsNotesText(
            parentItemKeys = listOf("P0", "P1"),
            fetchNotesPage = { request ->
                offsetRequests += request
                fixture.drop(request.offset).take(request.limit)
            }
        )
        val keysetRequests = mutableListOf<FtsNotesPageRequest>()
        val keysetResult = collectBoundedFtsNotesText(
            parentItemKeys = listOf("P0", "P1"),
            fetchNotesPage = { request ->
                keysetRequests += request
                fixture.filter { row ->
                    val parent = row.parentItemKey!!
                    legacyCompareSqliteBinary(parent, request.afterParentKey) > 0 ||
                        (parent == request.afterParentKey && row.rowId > request.afterRowId)
                }.take(request.limit)
            }
        )
        assertEquals(offsetResult, keysetResult)
        assertEquals(listOf(0, 32), offsetRequests.map { it.offset })
        assertEquals(listOf(0, 32), keysetRequests.map { it.offset })
        assertEquals("P0", keysetRequests[1].afterParentKey)
        assertEquals(32L, keysetRequests[1].afterRowId)

        // A repeated full page is rejected in both modes (offset ignores offset / keyset ignores cursor).
        val fullFixture = rows(64, startRowId = 1L)
        expectIae("FTS notes page did not advance") {
            collectBoundedFtsNotesText(parentItemKeys = listOf("P0"), fetchNotesPage = { request ->
                // Buggy offset mode: always restarts at row 1.
                fullFixture.take(request.limit)
            })
        }
        expectIae("FTS notes page did not advance") {
            collectBoundedFtsNotesText(parentItemKeys = listOf("P0"), fetchNotesPage = { request ->
                // Buggy keyset mode: uses >= instead of strict >, so the cursor never advances.
                fullFixture
                    .filter { legacyCompareSqliteBinary(it.parentItemKey!!, request.afterParentKey) >= 0 }
                    .take(request.limit)
            })
        }
        Unit
    }

    @Test
    fun builder_opByOpEquivalence() {
        data class Case(val name: String, val notes: List<Pair<String, String>>)
        val cases = listOf(
            Case("empty", emptyList()),
            Case("blank rows", listOf("" to "", "   " to "   ", "\t" to "  ")),
            Case("fullwidth", listOf("" to "\u3000", "a" to "\u3000b")),
            Case("ascii spaces", listOf("  Title  " to "  body  ", "   " to "x")),
            Case("astral truncation", listOf("" to "A".repeat(31_999) + "\uD83D\uDE00" + "TAIL")),
            Case("five 10k", List(5) { "" to "A".repeat(10_000) }),
            Case("exact 32000", listOf("" to "A".repeat(32_000))),
            Case("exact 32000 trailing space", listOf("" to "A".repeat(31_999), "" to "B")),
            Case("remaining 1 code point emoji", listOf("" to "A".repeat(31_998), "" to "\uD83D\uDE00")),
            Case("append after full", listOf("" to "A".repeat(32_000), "" to "LATER")),
            Case("full then blank then text", listOf("" to "A".repeat(32_000), "" to "", "" to "MORE"))
        )
        for (case in cases) {
            val builder = BoundedFtsNotesTextBuilder()
            for ((title, plainText) in case.notes) builder.append(title, plainText)
            val fromBuilder = builder.text()
            val fromOracle = legacyBoundedFtsNotesText(case.notes)
            assertEquals("${case.name}: builder vs oracle", fromOracle, fromBuilder)
            assertNoLoneSurrogates("${case.name}: builder", fromBuilder)
            assertNoLoneSurrogates("${case.name}: oracle", fromOracle)
            val rows = case.notes.map {
                NoteFtsSourceRow(parentItemKey = "P", title = it.first, plainText = it.second)
            }
            assertEquals(
                "${case.name}: rows helper vs oracle",
                fromOracle,
                buildBoundedFtsNotesTextRows(rows)
            )
            assertEquals(
                "${case.name}: code point count",
                fromOracle.codePointCount(0, fromOracle.length),
                fromBuilder.codePointCount(0, fromBuilder.length)
            )
        }

        // Explicit boundary expectations with literal 32_000.
        val truncated = BoundedFtsNotesTextBuilder().apply {
            append("", "A".repeat(31_999) + "\uD83D\uDE00" + "TAIL")
        }
        assertTrue(truncated.isClosed)
        assertEquals(32_000, truncated.text().codePointCount(0, truncated.text().length))
        assertTrue(truncated.text().endsWith("\uD83D\uDE00"))
        assertFalse(truncated.text().contains("TAIL"))

        val trailing = BoundedFtsNotesTextBuilder().apply {
            append("", "A".repeat(31_999))
            append("", "B")
        }
        assertEquals("A".repeat(31_999) + " ", trailing.text())
        assertTrue(trailing.isClosed)

        val emojiLast = BoundedFtsNotesTextBuilder().apply {
            append("", "A".repeat(31_998))
            append("", "\uD83D\uDE00")
        }
        assertEquals("A".repeat(31_998) + " \uD83D\uDE00", emojiLast.text())
        assertEquals(32_000, emojiLast.text().codePointCount(0, emojiLast.text().length))
        assertTrue(emojiLast.isClosed)

        val afterFull = BoundedFtsNotesTextBuilder().apply {
            append("", "A".repeat(32_000))
            append("", "LATER")
        }
        assertEquals("A".repeat(32_000), afterFull.text())
        assertTrue(afterFull.isClosed)

        val notClosed = BoundedFtsNotesTextBuilder()
        notClosed.append("", "   ")
        assertFalse(notClosed.isClosed)
        assertEquals("", notClosed.text())
        assertEquals("", buildBoundedFtsNotesTextRows(emptyList()))
    }

    @Test
    fun incremental_deleteChunk500_activeTagsNotesInsert25() = runBlocking {
        val keys = (0 until 1_201).map { "K%05d".format(it) }
        val activeKeys = (0 until 30).map { "K%05d".format(it * 40) }
        val activeSet = activeKeys.toSet()
        val sourceNotes = mutableListOf<NoteFtsSourceRow>()
        val allNotes = mutableListOf<NoteFtsPageRow>()
        var rowId = 0L
        for ((index, parent) in activeKeys.withIndex()) {
            val count = if (index == 0) 40 else 1
            repeat(count) { n ->
                val plain = "n$parent-$n"
                sourceNotes += NoteFtsSourceRow(parent, "", plain)
                allNotes += NoteFtsPageRow(parent, "", plain, ++rowId)
            }
        }
        val allTags = activeKeys.flatMap { key -> listOf(tag(key, "A-$key"), tag(key, "z-$key")) }
        val activeSources = activeKeys.map { sourceRow(it, abstractNote = "Abs $it") }
        val deleteChunks = mutableListOf<List<String>>()
        val activeFetches = mutableListOf<List<String>>()
        val tagFetches = mutableListOf<List<String>>()
        val notesParents = mutableListOf<List<String>>()
        val insertSizes = mutableListOf<Int>()
        val inserted = mutableListOf<ItemFtsEntity>()

        rebuildFtsForItemKeys(
            itemKeys = keys,
            fetchActiveItems = { batch ->
                activeFetches += batch.toList()
                batch.filter { it in activeSet }.map { sourceRow(it, abstractNote = "Abs $it") }
            },
            fetchTags = { batch ->
                tagFetches += batch.toList()
                allTags.filter { it.itemKey in batch }
                    .sortedWith(Comparator { a, b ->
                        val byItem = legacyCompareSqliteBinary(a.itemKey, b.itemKey)
                        if (byItem != 0) byItem else legacyCompareSqliteBinary(a.tag, b.tag)
                    })
            },
            fetchNotesPage = { request ->
                notesParents += request.parentItemKeys.toList()
                val parentSet = request.parentItemKeys.toSet()
                allNotes.filter { it.parentItemKey in parentSet }.drop(request.offset).take(request.limit)
            },
            deleteEntries = { chunk -> deleteChunks += chunk.toList() },
            insertEntries = { entries -> insertSizes += entries.size; inserted += entries }
        )

        assertEquals(listOf(500, 500, 201), deleteChunks.map { it.size })
        assertEquals(keys.chunked(500), deleteChunks)
        assertEquals(49, activeFetches.size)
        assertTrue("active fetch batch must be <=25", activeFetches.all { it.size <= 25 })
        assertTrue("tags batch must be <=25", tagFetches.all { it.size <= 25 })
        assertTrue("notes parents must be <=25", notesParents.all { it.size <= 25 })
        assertTrue("insert batch must be <=25", insertSizes.all { it <= 25 })
        assertEquals(30, insertSizes.size)
        assertEquals(30, inserted.size)
        assertEquals(30, insertSizes.sum())
        assertTrue("fixture must contain >25 active parents", activeKeys.size > 25)
        val activeBatches = tagFetches.count { batch -> batch.any { it in activeSet } }
        assertEquals("empty active batches must not fetch tags/notes/insert", 30, activeBatches)
        val expected = legacyBuildExpectedEntries(activeSources, allTags, sourceNotes, truncateInputs = false)
        assertFtsEntriesEqualByKey(expected, inserted)
    }

    @Test
    fun incremental_trimsAndSkipsEmpty() = runBlocking {
        val deleteChunks = mutableListOf<List<String>>()
        val activeFetches = mutableListOf<List<String>>()
        var tagCalls = 0
        var notesCalls = 0
        var insertCalls = 0
        rebuildFtsForItemKeys(
            itemKeys = listOf(" P1 ", "", "  ", "P1", "P2", " P1 "),
            fetchActiveItems = { batch -> activeFetches += batch.toList(); emptyList() },
            fetchTags = { tagCalls++; emptyList() },
            fetchNotesPage = { notesCalls++; emptyList() },
            deleteEntries = { chunk -> deleteChunks += chunk.toList() },
            insertEntries = { insertCalls++ }
        )
        assertEquals(listOf(listOf("P1", "P2")), deleteChunks)
        assertEquals(listOf(listOf("P1", "P2")), activeFetches)
        assertEquals(0, tagCalls)
        assertEquals(0, notesCalls)
        assertEquals(0, insertCalls)

        // A trimmed active key is rebuilt through the shared pipeline.
        val activeDeletes = mutableListOf<List<String>>()
        val activeInserts = mutableListOf<List<ItemFtsEntity>>()
        val activeTags = listOf(tag("P1", "t1"))
        rebuildFtsForItemKeys(
            itemKeys = listOf("  P1  ", "P1", " ", ""),
            fetchActiveItems = { batch -> batch.filter { it == "P1" }.map { sourceRow(it) } },
            fetchTags = { batch -> activeTags.filter { it.itemKey in batch } },
            fetchNotesPage = { request ->
                if (request.offset == 0) listOf(NoteFtsPageRow("P1", "", "note body", 1L)) else emptyList()
            },
            deleteEntries = { chunk -> activeDeletes += chunk.toList() },
            insertEntries = { entries -> activeInserts += entries.toList() }
        )
        assertEquals(listOf(listOf("P1")), activeDeletes)
        assertEquals(1, activeInserts.size)
        assertEquals(listOf("P1"), activeInserts.single().map { it.itemKey })
        val expectedP1 = legacyBuildExpectedEntries(
            listOf(sourceRow("P1")),
            activeTags,
            listOf(NoteFtsSourceRow("P1", "", "note body")),
            truncateInputs = false
        )
        assertFtsEntriesEqualByKey(expectedP1, activeInserts.flatten())

        // Empty inputs perform zero callbacks on both the public and normalized entry points.
        for (emptyKeys in listOf(emptyList<String>(), listOf("", "   ", "\t"))) {
            var calls = 0
            rebuildFtsForItemKeys(
                itemKeys = emptyKeys,
                fetchActiveItems = { calls++; emptyList() },
                fetchTags = { calls++; emptyList() },
                fetchNotesPage = { calls++; emptyList() },
                deleteEntries = { calls++ },
                insertEntries = { calls++ }
            )
            assertEquals(0, calls)
            rebuildFtsForNormalizedItemKeys(
                keys = emptyList(),
                fetchActiveItems = { calls++; emptyList() },
                fetchTags = { calls++; emptyList() },
                fetchNotesPage = { calls++; emptyList() },
                deleteEntries = { calls++ },
                insertEntries = { calls++ }
            )
            assertEquals(0, calls)
        }
    }

    @Test
    fun parametersOutOfRange_rejected() = runBlocking {
        suspend fun expectRejected(
            pageSize: Int = 100,
            notesParentBatchSize: Int = 25,
            notesPageSize: Int = 32,
            messagePart: String
        ) {
            var calls = 0
            expectIae(messagePart) {
                rebuildFtsIndexInPages(
                    pageSize = pageSize,
                    notesParentBatchSize = notesParentBatchSize,
                    notesPageSize = notesPageSize,
                    fetchFirstPage = { calls++; emptyList() },
                    fetchAfterKeyPage = { _, _ -> calls++; emptyList() },
                    fetchTags = { calls++; emptyList() },
                    fetchNotesPage = { calls++; emptyList() },
                    insertEntries = { calls++ },
                    deleteAllFts = { calls++ }
                )
            }
            assertEquals("no callback may run before parameter validation", 0, calls)
        }
        expectRejected(pageSize = 0, messagePart = "pageSize out of range: 0")
        expectRejected(pageSize = 101, messagePart = "pageSize out of range: 101")
        expectRejected(notesParentBatchSize = 0, messagePart = "notesParentBatchSize out of range: 0")
        expectRejected(notesParentBatchSize = 26, messagePart = "notesParentBatchSize out of range: 26")
        expectRejected(notesPageSize = 0, messagePart = "notesPageSize out of range: 0")
        expectRejected(notesPageSize = 33, messagePart = "notesPageSize out of range: 33")
        expectIae("notesPageSize must be in 1..32") {
            collectBoundedFtsNotesText(
                parentItemKeys = listOf("P0"),
                notesPageSize = 0,
                fetchNotesPage = { fail("fetch must not run"); emptyList() }
            )
        }
        expectIae("notesPageSize must be in 1..32") {
            collectBoundedFtsNotesText(
                parentItemKeys = listOf("P0"),
                notesPageSize = 33,
                fetchNotesPage = { fail("fetch must not run"); emptyList() }
            )
        }

        // Valid smaller values page normally (pageSize=2, notesParentBatchSize=2, notesPageSize=2).
        val items = (1..5).map { sourceRow("K$it") }
        val allNotes = listOf(
            NoteFtsPageRow("K1", "", "n1", 1L),
            NoteFtsPageRow("K1", "", "n2", 2L),
            NoteFtsPageRow("K1", "", "n3", 3L),
            NoteFtsPageRow("K2", "", "n4", 4L)
        )
        val itemPageCalls = mutableListOf<String>()
        val firstBatchRequests = mutableListOf<FtsNotesPageRequest>()
        var batchIndex = 0
        val insertSizes = mutableListOf<Int>()
        val inserted = mutableListOf<ItemFtsEntity>()
        rebuildFtsIndexInPages(
            pageSize = 2,
            notesParentBatchSize = 2,
            notesPageSize = 2,
            fetchFirstPage = { limit -> itemPageCalls += "first:$limit"; items.take(limit) },
            fetchAfterKeyPage = { afterKey, limit ->
                itemPageCalls += "after:$afterKey:$limit"
                items.filter { compareSqliteBinary(it.key, afterKey) > 0 }.take(limit)
            },
            fetchTags = { emptyList() },
            fetchNotesPage = { request ->
                if (batchIndex == 0) firstBatchRequests += request
                val parentSet = request.parentItemKeys.toSet()
                allNotes.filter { it.parentItemKey in parentSet }.drop(request.offset).take(request.limit)
            },
            insertEntries = { entries ->
                insertSizes += entries.size
                inserted += entries
                batchIndex++
            },
            deleteAllFts = {}
        )
        assertEquals(listOf("first:2", "after:K2:2", "after:K4:2"), itemPageCalls)
        assertEquals(listOf(2, 2, 1), insertSizes)
        assertEquals(listOf(0, 2, 4), firstBatchRequests.map { it.offset })
        assertTrue(firstBatchRequests.all { it.limit == 2 })
        assertTrue(firstBatchRequests.all { it.parentItemKeys == listOf("K1", "K2") })
        val expected = legacyBuildExpectedEntries(
            items,
            emptyList(),
            listOf(
                NoteFtsSourceRow("K1", "", "n1"),
                NoteFtsSourceRow("K1", "", "n2"),
                NoteFtsSourceRow("K1", "", "n3"),
                NoteFtsSourceRow("K2", "", "n4")
            ),
            truncateInputs = false
        )
        assertFtsEntriesEqualByKey(expected, inserted)
    }

    @Test
    fun callbackFailuresPropagateUnchanged() = runBlocking {
        suspend fun capture(block: suspend () -> Unit): Throwable? = try {
            block()
            null
        } catch (t: Throwable) {
            t
        }
        val items = (0 until 30).map { sourceRow("K%02d".format(it)) } // two batches: 25 + 5

        for (sentinel in listOf(OutOfMemoryError("SENTINEL_DELETE_OOM"), CancellationException("SENTINEL_DELETE_CE"))) {
            var laterCalls = 0
            val thrown = capture {
                rebuildFtsIndexInPages(
                    fetchFirstPage = { laterCalls++; emptyList() },
                    fetchAfterKeyPage = { _, _ -> laterCalls++; emptyList() },
                    fetchTags = { laterCalls++; emptyList() },
                    fetchNotesPage = { laterCalls++; emptyList() },
                    insertEntries = { laterCalls++ },
                    deleteAllFts = { throw sentinel }
                )
            }
            assertSame(sentinel, thrown)
            assertEquals(0, laterCalls)
        }

        for (sentinel in listOf(OutOfMemoryError("SENTINEL_FIRST_OOM"), CancellationException("SENTINEL_FIRST_CE"))) {
            var laterCalls = 0
            val thrown = capture {
                rebuildFtsIndexInPages(
                    fetchFirstPage = { throw sentinel },
                    fetchAfterKeyPage = { _, _ -> laterCalls++; emptyList() },
                    fetchTags = { laterCalls++; emptyList() },
                    fetchNotesPage = { laterCalls++; emptyList() },
                    insertEntries = { laterCalls++ },
                    deleteAllFts = {}
                )
            }
            assertSame(sentinel, thrown)
            assertEquals(0, laterCalls)
        }

        for (sentinel in listOf(OutOfMemoryError("SENTINEL_TAGS_OOM"), CancellationException("SENTINEL_TAGS_CE"))) {
            var tagCalls = 0
            var notesCalls = 0
            var insertCalls = 0
            val thrown = capture {
                rebuildFtsIndexInPages(
                    fetchFirstPage = { items },
                    fetchAfterKeyPage = { _, _ -> emptyList() },
                    fetchTags = { tagCalls++; throw sentinel },
                    fetchNotesPage = { notesCalls++; emptyList() },
                    insertEntries = { insertCalls++ },
                    deleteAllFts = {}
                )
            }
            assertSame(sentinel, thrown)
            assertEquals(1, tagCalls)
            assertEquals(0, notesCalls)
            assertEquals(0, insertCalls)
        }

        for (sentinel in listOf(OutOfMemoryError("SENTINEL_NOTES_OOM"), CancellationException("SENTINEL_NOTES_CE"))) {
            var notesCalls = 0
            var insertCalls = 0
            val thrown = capture {
                rebuildFtsIndexInPages(
                    fetchFirstPage = { items },
                    fetchAfterKeyPage = { _, _ -> emptyList() },
                    fetchTags = { emptyList() },
                    fetchNotesPage = { notesCalls++; throw sentinel },
                    insertEntries = { insertCalls++ },
                    deleteAllFts = {}
                )
            }
            assertSame(sentinel, thrown)
            assertEquals(1, notesCalls)
            assertEquals(0, insertCalls)
        }

        // A failing insert stops every later batch.
        for (sentinel in listOf(OutOfMemoryError("SENTINEL_INSERT_OOM"), CancellationException("SENTINEL_INSERT_CE"))) {
            var tagCalls = 0
            var notesCalls = 0
            var insertCalls = 0
            val thrown = capture {
                rebuildFtsIndexInPages(
                    fetchFirstPage = { items },
                    fetchAfterKeyPage = { _, _ -> emptyList() },
                    fetchTags = { tagCalls++; emptyList() },
                    fetchNotesPage = { notesCalls++; emptyList() },
                    insertEntries = { insertCalls++; throw sentinel },
                    deleteAllFts = {}
                )
            }
            assertSame(sentinel, thrown)
            assertEquals(1, tagCalls)
            assertEquals(1, notesCalls)
            assertEquals(1, insertCalls)
        }
    }

    @Test
    fun collector_singleParentManyBlankNotesTerminatesWithinOffsetSteps() = runBlocking {
        suspend fun runBlankCase(count: Int): Pair<List<FtsNotesPageRequest>, Map<String, String>> {
            val allRows = (1..count).map { i ->
                NoteFtsPageRow("P0", if (i % 2 == 0) "" else "   ", if (i % 3 == 0) " " else "", i.toLong())
            }
            val requests = mutableListOf<FtsNotesPageRequest>()
            val result = collectBoundedFtsNotesText(
                parentItemKeys = listOf("P0"),
                fetchNotesPage = { request ->
                    requests += request
                    allRows.drop(request.offset).take(request.limit)
                }
            )
            return requests to result
        }

        val (requests200, result200) = runBlankCase(200)
        assertEquals(listOf(0, 32, 64, 96, 128, 160, 192), requests200.map { it.offset })
        assertEquals("ceil(200 / 32) short tail page ends the loop", 7, requests200.size)
        assertTrue(requests200.all { it.limit == 32 })
        assertEquals("", requests200.first().afterParentKey)
        assertEquals(Long.MIN_VALUE, requests200.first().afterRowId)
        for (i in 1 until requests200.size) {
            assertEquals("P0", requests200[i].afterParentKey)
            assertEquals(i * 32L, requests200[i].afterRowId)
        }
        assertEquals(mapOf("P0" to ""), result200)
        assertEquals(legacyBoundedFtsNotesText((1..200).map { "" to " " }), result200.getValue("P0"))
        assertTrue(result200.getValue("P0").isEmpty())

        val (requests224, result224) = runBlankCase(224)
        assertEquals(listOf(0, 32, 64, 96, 128, 160, 192, 224), requests224.map { it.offset })
        assertEquals("7 full pages plus the empty tail page", 8, requests224.size)
        for (i in 1 until requests224.size) {
            assertEquals("P0", requests224[i].afterParentKey)
            assertEquals(i * 32L, requests224[i].afterRowId)
        }
        assertEquals(mapOf("P0" to ""), result224)
        assertEquals("", result224.getValue("P0"))
    }

    @Test
    fun collector_repeatedPageWithBlankRows_rejected() = runBlocking {
        // Stalled stub: always the same full page with the same rowIds 1..32.
        val stalledPage = (1L..32L).map { NoteFtsPageRow("P0", "", " ", it) }
        var fetchCalls = 0
        val error = expectIae("FTS notes page did not advance") {
            collectBoundedFtsNotesText(
                parentItemKeys = listOf("P0"),
                fetchNotesPage = { fetchCalls++; stalledPage }
            )
        }
        assertEquals("FTS notes page did not advance", error.message)
        assertEquals("a stalled page must fail on page 2, not hang", 2, fetchCalls)

        // Identical blank content but increasing rowIds (33..64, 65..96): accepted and paged to the empty tail.
        val identicalBlankRows = (1L..96L).map { NoteFtsPageRow("P0", "", " ", it) }
        val blankRequests = mutableListOf<FtsNotesPageRequest>()
        val blankResult = collectBoundedFtsNotesText(
            parentItemKeys = listOf("P0"),
            fetchNotesPage = { request ->
                blankRequests += request
                identicalBlankRows.drop(request.offset).take(request.limit)
            }
        )
        assertEquals(listOf(0, 32, 64, 96), blankRequests.map { it.offset })
        assertEquals(
            listOf(32, 32, 32, 0),
            blankRequests.map { request -> identicalBlankRows.drop(request.offset).take(request.limit).size }
        )
        assertEquals("P0", blankRequests[1].afterParentKey)
        assertEquals(32L, blankRequests[1].afterRowId)
        assertEquals("P0", blankRequests[2].afterParentKey)
        assertEquals(64L, blankRequests[2].afterRowId)
        assertEquals(mapOf("P0" to ""), blankResult)
        assertEquals(
            legacyBoundedFtsNotesText(identicalBlankRows.map { it.title to it.plainText }),
            blankResult.getValue("P0")
        )

        // Identical non-blank template content repeated 70 times with increasing rowIds: legal and full.
        val repeatedTemplateRows = (1L..70L).map { NoteFtsPageRow("P0", "T", "X", it) }
        val templateRequests = mutableListOf<FtsNotesPageRequest>()
        val templateResult = collectBoundedFtsNotesText(
            parentItemKeys = listOf("P0"),
            fetchNotesPage = { request ->
                templateRequests += request
                repeatedTemplateRows.drop(request.offset).take(request.limit)
            }
        )
        assertEquals(listOf(0, 32, 64), templateRequests.map { it.offset })
        assertEquals(
            listOf((1L..32L).toList(), (33L..64L).toList(), (65L..70L).toList()),
            listOf(
                repeatedTemplateRows.drop(0).take(32).map { it.rowId },
                repeatedTemplateRows.drop(32).take(32).map { it.rowId },
                repeatedTemplateRows.drop(64).take(32).map { it.rowId }
            )
        )
        val expectedTemplate = legacyBoundedFtsNotesText(List(70) { "T" to "X" })
        assertEquals(expectedTemplate, templateResult.getValue("P0"))
        assertEquals(279, expectedTemplate.codePointCount(0, expectedTemplate.length))
    }

    @Test
    fun normalizedRebuildSkipsTrimDistinctAndKeepsChunkBounds() = runBlocking {
        val keys = (0 until 1_201).map { "K%05d".format(it) }
        val activeKeys = (0 until 60).map { "K%05d".format(it * 20) }
        val activeSet = activeKeys.toSet()
        val sourceNotes = mutableListOf<NoteFtsSourceRow>()
        val allNotes = mutableListOf<NoteFtsPageRow>()
        var rowId = 0L
        for ((index, parent) in activeKeys.withIndex()) {
            val count = if (index == 0) 40 else 1
            repeat(count) { n ->
                val plain = "b$parent-$n"
                sourceNotes += NoteFtsSourceRow(parent, "", plain)
                allNotes += NoteFtsPageRow(parent, "", plain, ++rowId)
            }
        }
        val allTags = activeKeys.flatMap { key -> listOf(tag(key, "A-$key"), tag(key, "z-$key")) }
        val activeSources = activeKeys.map { sourceRow(it) }
        val deleteChunks = mutableListOf<List<String>>()
        val activeFetches = mutableListOf<List<String>>()
        val tagFetches = mutableListOf<List<String>>()
        val notesParents = mutableListOf<List<String>>()
        val insertSizes = mutableListOf<Int>()
        val inserted = mutableListOf<ItemFtsEntity>()

        rebuildFtsForNormalizedItemKeys(
            keys = keys,
            fetchActiveItems = { batch ->
                activeFetches += batch.toList()
                batch.filter { it in activeSet }.map { sourceRow(it) }
            },
            fetchTags = { batch ->
                tagFetches += batch.toList()
                allTags.filter { it.itemKey in batch }
                    .sortedWith(Comparator { a, b ->
                        val byItem = legacyCompareSqliteBinary(a.itemKey, b.itemKey)
                        if (byItem != 0) byItem else legacyCompareSqliteBinary(a.tag, b.tag)
                    })
            },
            fetchNotesPage = { request ->
                notesParents += request.parentItemKeys.toList()
                val parentSet = request.parentItemKeys.toSet()
                allNotes.filter { it.parentItemKey in parentSet }.drop(request.offset).take(request.limit)
            },
            deleteEntries = { chunk -> deleteChunks += chunk.toList() },
            insertEntries = { entries -> insertSizes += entries.size; inserted += entries }
        )

        assertEquals(listOf(500, 500, 201), deleteChunks.map { it.size })
        assertEquals("delete chunks must be exact contiguous slices of the input", keys.chunked(500), deleteChunks)
        assertEquals(keys.subList(0, 500), deleteChunks[0])
        assertEquals(keys.subList(500, 1_000), deleteChunks[1])
        assertEquals(keys.subList(1_000, 1_201), deleteChunks[2])
        assertEquals(49, activeFetches.size)
        assertTrue("active fetch batch must be <=25", activeFetches.all { it.size <= 25 })
        assertTrue("tags batch must be <=25", tagFetches.all { it.size <= 25 })
        assertTrue("notes parents must be <=25", notesParents.all { it.size <= 25 })
        assertTrue("insert batch must be <=25", insertSizes.all { it <= 25 })
        assertEquals(60, inserted.size)
        assertEquals(60, insertSizes.sum())
        assertTrue("fixture must contain >25 active parents", activeKeys.size > 25)
        val expected = legacyBuildExpectedEntries(activeSources, allTags, sourceNotes, truncateInputs = false)
        assertFtsEntriesEqualByKey(expected, inserted)

        // No-trim probe: already-shaped keys go to delete and active fetch exactly as given.
        val probeKeys = listOf(" P1 ", "P1", "P2 ", " P2", "P2")
        val probeDeletes = mutableListOf<List<String>>()
        val probeActiveFetches = mutableListOf<List<String>>()
        rebuildFtsForNormalizedItemKeys(
            keys = probeKeys,
            fetchActiveItems = { batch -> probeActiveFetches += batch.toList(); emptyList() },
            fetchTags = { fail("no active items so tags must not be fetched"); emptyList() },
            fetchNotesPage = { fail("no active items so notes must not be fetched"); emptyList() },
            deleteEntries = { chunk -> probeDeletes += chunk.toList() },
            insertEntries = { fail("no active items so nothing may be inserted") }
        )
        assertEquals(listOf(probeKeys), probeDeletes)
        assertEquals(listOf(probeKeys), probeActiveFetches)

        // Duplicate keys are not merged; chunk boundaries follow the original length (501 -> [500, 1]).
        val duplicateKeys = (0 until 500).map { "K%05d".format(it) } + "K00000"
        val duplicateChunks = mutableListOf<List<String>>()
        val duplicateActiveFetches = mutableListOf<List<String>>()
        rebuildFtsForNormalizedItemKeys(
            keys = duplicateKeys,
            fetchActiveItems = { batch -> duplicateActiveFetches += batch.toList(); emptyList() },
            fetchTags = { emptyList() },
            fetchNotesPage = { emptyList() },
            deleteEntries = { chunk -> duplicateChunks += chunk.toList() },
            insertEntries = {}
        )
        assertEquals(listOf(500, 1), duplicateChunks.map { it.size })
        assertEquals(duplicateKeys.subList(0, 500), duplicateChunks[0])
        assertEquals(listOf("K00000"), duplicateChunks[1])
        assertEquals(21, duplicateActiveFetches.size) // 20 batches of 25 + 1 single-key batch
        assertTrue(duplicateActiveFetches.all { it.size <= 25 })
        assertEquals(duplicateKeys, duplicateActiveFetches.flatten())
    }

    private fun assertNoLoneSurrogates(label: String, text: String) {
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (Character.isHighSurrogate(c)) {
                assertTrue(
                    "$label: lone high surrogate at $i",
                    i + 1 < text.length && Character.isLowSurrogate(text[i + 1])
                )
                i += 2
            } else {
                assertFalse("$label: lone low surrogate at $i", Character.isLowSurrogate(c))
                i++
            }
        }
    }
}

private fun sourceRow(
    key: String,
    title: String = "Title $key",
    creatorsSummary: String = "Author $key",
    publicationTitle: String = "Venue $key",
    abstractNote: String = "Abstract $key",
    creatorsJson: String = """[{"creatorType":"author","firstName":"Ada","lastName":"Lovelace"}]"""
): ItemFtsSourceRow = ItemFtsSourceRow(
    key = key,
    title = title,
    creatorsSummary = creatorsSummary,
    publicationTitle = publicationTitle,
    abstractNote = abstractNote,
    creatorsJson = creatorsJson
)

private suspend fun expectIae(messagePart: String, block: suspend () -> Unit): IllegalArgumentException {
    try {
        block()
    } catch (e: IllegalArgumentException) {
        assertTrue("expected '$messagePart' in '${e.message}'", e.message.orEmpty().contains(messagePart))
        return e
    }
    fail("expected IllegalArgumentException containing '$messagePart'")
    throw AssertionError("unreachable")
}
