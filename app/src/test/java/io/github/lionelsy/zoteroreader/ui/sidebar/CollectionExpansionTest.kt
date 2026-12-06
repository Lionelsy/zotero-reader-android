package io.github.lionelsy.zoteroreader.ui.sidebar

import io.github.lionelsy.zoteroreader.data.db.CollectionEntity
import io.github.lionelsy.zoteroreader.data.db.CollectionWithCount
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM contract for the sidebar collection expansion policy:
 * effective = (defaults - collapsed) + pinned.
 */
class CollectionExpansionTest {

    private fun entry(key: String, parentKey: String? = null, count: Int = 0) =
        CollectionWithCount(
            collection = CollectionEntity(key = key, name = key, parentKey = parentKey),
            directItemCount = count
        )

    private val tree = listOf(
        entry("A", count = 2),
        entry("B", parentKey = "A", count = 3),
        entry("C", count = 1),
        entry("D", parentKey = "C", count = 4)
    )

    @Test
    fun defaultExpandedKeys_expandsOnlyTopLevelCollectionsWithChildren() {
        assertEquals(setOf("A", "C"), CollectionExpansion.defaultExpandedKeys(tree))
        assertEquals(emptySet<String>(), CollectionExpansion.defaultExpandedKeys(emptyList()))
    }

    @Test
    fun resolveExpandedKeys_appliesCollapsedAndPinnedAndDropsUnknownKeys() {
        val expanded = CollectionExpansion.resolveExpandedKeys(
            entries = tree,
            collapsed = setOf("A", "ghost-collapsed"),
            pinned = setOf("B", "ghost-pinned")
        )
        assertEquals(setOf("B", "C"), expanded)
    }

    @Test
    fun toggle_collapsePinsAndExpandClearsCollapse() {
        val collapsed = CollectionExpansion.toggle(
            expandedNow = true,
            collapsed = emptySet(),
            pinned = setOf("B"),
            key = "A"
        )
        assertEquals(setOf("A"), collapsed.collapsed)
        assertTrue("Collapsing must remove the pin", "A" !in collapsed.pinned)

        val expanded = CollectionExpansion.toggle(
            expandedNow = false,
            collapsed = setOf("A"),
            pinned = emptySet(),
            key = "A"
        )
        assertTrue("Expanding must clear the collapse", "A" !in expanded.collapsed)
        assertEquals(setOf("A"), expanded.pinned)
    }

    @Test
    fun expand_revealsAncestorChainAndClearsTheirCollapsedState() {
        val change = CollectionExpansion.expand(
            keys = listOf("A", "B"),
            collapsed = setOf("A", "B", "C"),
            pinned = setOf("D")
        )
        assertEquals(setOf("C"), change.collapsed)
        assertEquals(setOf("D", "A", "B"), change.pinned)
        assertTrue(
            "Ancestors must be expanded by the resolved policy",
            CollectionExpansion.resolveExpandedKeys(
                entries = tree,
                collapsed = change.collapsed,
                pinned = change.pinned
            ).containsAll(listOf("A", "B"))
        )
    }
}
