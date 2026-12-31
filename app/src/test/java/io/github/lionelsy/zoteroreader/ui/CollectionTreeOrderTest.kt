package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.data.db.CollectionEntity
import io.github.lionelsy.zoteroreader.data.db.CollectionItemMembership
import io.github.lionelsy.zoteroreader.data.db.CollectionWithCount
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behaviour of the sidebar collection tree: case-insensitive sibling ordering at every level,
 * depth-first expansion that emits descendants right after their parent, the depth bound, and
 * subtree item counts that count a paper shared by a parent and its child once.
 */
class CollectionTreeOrderTest {

    @Test
    fun siblingsSortByNameIgnoringCaseAtEveryLevel() {
        val entries = listOf(
            collection("ROOT_B", "beta", parentKey = null, directItemCount = 1),
            collection("ROOT_C", "gamma", parentKey = null, directItemCount = 0),
            collection("ROOT_A", "Alpha", parentKey = null, directItemCount = 2),
            collection("A_CHILD_2", "delta", parentKey = "ROOT_A", directItemCount = 0),
            collection("A_CHILD_1", "Charlie", parentKey = "ROOT_A", directItemCount = 1),
            collection("A_GRAND_1", "echo", parentKey = "A_CHILD_1", directItemCount = 1)
        )

        val collapsed = MainViewModel.buildVisibleCollectionTree(
            entries = entries,
            expandedKeys = emptySet(),
            memberships = emptyList()
        )
        assertEquals(
            listOf("Alpha", "beta", "gamma"),
            collapsed.map { it.collection.name }
        )
        assertEquals(listOf("ROOT_A", "ROOT_B", "ROOT_C"), collapsed.map { it.collection.key })
        assertEquals(listOf(0, 0, 0), collapsed.map { it.depth })

        val expanded = MainViewModel.buildVisibleCollectionTree(
            entries = entries,
            expandedKeys = setOf("ROOT_A", "A_CHILD_1"),
            memberships = emptyList()
        )
        assertEquals(
            listOf("Alpha", "Charlie", "echo", "delta", "beta", "gamma"),
            expanded.map { it.collection.name }
        )
        assertEquals(
            listOf("ROOT_A", "A_CHILD_1", "A_GRAND_1", "A_CHILD_2", "ROOT_B", "ROOT_C"),
            expanded.map { it.collection.key }
        )
        assertEquals(listOf(0, 1, 2, 1, 0, 0), expanded.map { it.depth })
    }

    @Test
    fun expandedParentEmitsDescendantsDepthFirstWhileCollapsedDoesNot() {
        val entries = listOf(
            collection("QUEEN", "Queen", parentKey = null, directItemCount = 0),
            collection("PARENT", "Parent", parentKey = null, directItemCount = 2),
            collection("CHILD_B", "Beta", parentKey = "PARENT", directItemCount = 0),
            collection("CHILD_A", "Alpha", parentKey = "PARENT", directItemCount = 2),
            collection("GRAND_A", "Gamma", parentKey = "CHILD_A", directItemCount = 1)
        )
        val memberships = listOf(
            CollectionItemMembership("PARENT", "I1"),
            CollectionItemMembership("PARENT", "SHARED"),
            CollectionItemMembership("CHILD_A", "SHARED"),
            CollectionItemMembership("CHILD_A", "I2"),
            CollectionItemMembership("GRAND_A", "I3")
        )

        val collapsed = MainViewModel.buildVisibleCollectionTree(
            entries = entries,
            expandedKeys = emptySet(),
            memberships = memberships
        )
        assertEquals(listOf("PARENT", "QUEEN"), collapsed.map { it.collection.key })
        val collapsedParent = collapsed.single { it.collection.key == "PARENT" }
        assertTrue("a collapsed parent still knows it has children", collapsedParent.hasChildren)
        assertFalse(collapsedParent.isExpanded)
        assertEquals(
            "a paper filed in both a parent and its child is counted once",
            4,
            collapsedParent.recursiveItemCount
        )
        assertEquals(
            "a collapsed parent must not emit any descendant",
            setOf("PARENT", "QUEEN"),
            collapsed.map { it.collection.key }.toSet()
        )

        val parentExpanded = MainViewModel.buildVisibleCollectionTree(
            entries = entries,
            expandedKeys = setOf("PARENT"),
            memberships = memberships
        )
        assertEquals(
            listOf("PARENT", "CHILD_A", "CHILD_B", "QUEEN"),
            parentExpanded.map { it.collection.key }
        )
        assertEquals(listOf(0, 1, 1, 0), parentExpanded.map { it.depth })
        val expandedParent = parentExpanded.single { it.collection.key == "PARENT" }
        assertTrue(expandedParent.isExpanded)
        assertEquals(4, expandedParent.recursiveItemCount)
        val childA = parentExpanded.single { it.collection.key == "CHILD_A" }
        assertTrue("the child still has a hidden child of its own", childA.hasChildren)
        assertFalse(childA.isExpanded)
        assertEquals(3, childA.recursiveItemCount)
        val childB = parentExpanded.single { it.collection.key == "CHILD_B" }
        assertFalse(childB.hasChildren)
        assertEquals(0, childB.recursiveItemCount)

        val bothExpanded = MainViewModel.buildVisibleCollectionTree(
            entries = entries,
            expandedKeys = setOf("PARENT", "CHILD_A"),
            memberships = memberships
        )
        assertEquals(
            listOf("PARENT", "CHILD_A", "GRAND_A", "CHILD_B", "QUEEN"),
            bothExpanded.map { it.collection.key }
        )
        assertEquals(listOf(0, 1, 2, 1, 0), bothExpanded.map { it.depth })
        val grandA = bothExpanded.single { it.collection.key == "GRAND_A" }
        assertFalse(grandA.hasChildren)
        assertFalse(grandA.isExpanded)
        assertEquals(1, grandA.recursiveItemCount)
    }

    @Test
    fun depthBeyondLimitIsNotTraversed() {
        val chainKeys = (0..33).map { index -> "N" + index.toString().padStart(2, '0') }
        val entries = chainKeys.mapIndexed { index, key ->
            collection(
                key = key,
                name = "Chain $index",
                parentKey = if (index == 0) null else chainKeys[index - 1],
                directItemCount = 0
            )
        }

        val nodes = MainViewModel.buildVisibleCollectionTree(
            entries = entries,
            expandedKeys = chainKeys.toSet(),
            memberships = emptyList()
        )

        assertEquals("depth 0..32 must be emitted and depth 33 must be cut off", 33, nodes.size)
        assertEquals(chainKeys.take(33), nodes.map { it.collection.key })
        assertEquals((0..32).toList(), nodes.map { it.depth })
        assertEquals(1, nodes.count { it.depth == 32 })
        assertTrue("the node at depth 33 must not be emitted", nodes.none { it.depth == 33 })
        assertTrue(
            "the node at depth 33 must not be traversed",
            nodes.none { it.collection.key == chainKeys[33] }
        )
    }

    private fun collection(
        key: String,
        name: String,
        parentKey: String?,
        directItemCount: Int
    ): CollectionWithCount = CollectionWithCount(
        collection = CollectionEntity(key = key, name = name, parentKey = parentKey),
        directItemCount = directItemCount
    )
}
