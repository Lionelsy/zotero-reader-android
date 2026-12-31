package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.data.db.CollectionItemMembership
import io.github.lionelsy.zoteroreader.data.db.CollectionWithCount
import io.github.lionelsy.zoteroreader.data.db.LibraryQueryHelpers

internal const val MAX_COLLECTION_TREE_DEPTH = 32

internal fun buildVisibleCollectionTreeForUi(
    entries: List<CollectionWithCount>,
    expandedKeys: Set<String>,
    memberships: List<CollectionItemMembership>
): List<CollectionTreeNode> {
    if (entries.isEmpty()) return emptyList()

    // Break any cyclic parent chains (e.g. A <-> B) so every collection remains visible
    // in the sidebar tree rather than becoming orphaned from the root DFS traversal.
    val countByKey = entries.associate { it.collection.key to it.directItemCount }
    val acyclicCollections = LibraryQueryHelpers.breakCollectionParentCycles(
        entries.map { it.collection }
    )
    val sanitizedEntries = acyclicCollections.map { col ->
        CollectionWithCount(
            collection = col,
            directItemCount = countByKey[col.key] ?: 0
        )
    }

    val activeKeys = sanitizedEntries.mapTo(HashSet()) { it.collection.key }
    val childrenByParent = HashMap<String?, MutableList<CollectionWithCount>>()

    sanitizedEntries.forEach { entry ->
        val parent = entry.collection.parentKey?.takeIf { it in activeKeys && it != entry.collection.key }
        childrenByParent.getOrPut(parent) { mutableListOf() }.add(entry)
    }
    childrenByParent.values.forEach { list ->
        list.sortBy { it.collection.name.lowercase() }
    }

    val itemKeysByCollection = HashMap<String, MutableSet<String>>()
    memberships.forEach { membership ->
        itemKeysByCollection.getOrPut(membership.collectionKey) { HashSet() }
            .add(membership.itemKey)
    }

    // A paper filed in both a parent and a child collection appears in both direct counts;
    // the badge counts the union of item keys in the subtree so it is counted once.
    val recursiveKeysCache = HashMap<String, Set<String>>()
    fun recursiveItemKeys(key: String, visiting: MutableSet<String>, depth: Int): Set<String> {
        if (depth > MAX_COLLECTION_TREE_DEPTH) return emptySet()
        recursiveKeysCache[key]?.let { return it }
        if (!visiting.add(key)) return emptySet()
        val keys = HashSet(itemKeysByCollection[key].orEmpty())
        childrenByParent[key].orEmpty().forEach { child ->
            keys.addAll(recursiveItemKeys(child.collection.key, visiting, depth + 1))
        }
        visiting.remove(key)
        recursiveKeysCache[key] = keys
        return keys
    }

    val result = ArrayList<CollectionTreeNode>(sanitizedEntries.size)
    val visitedInTraversal = HashSet<String>()

    fun dfs(parentKey: String?, depth: Int) {
        if (depth > MAX_COLLECTION_TREE_DEPTH) return
        val children = childrenByParent[parentKey].orEmpty()
        for (child in children) {
            val key = child.collection.key
            if (!visitedInTraversal.add(key)) continue
            val grandChildren = childrenByParent[key].orEmpty()
            val hasChildren = grandChildren.isNotEmpty()
            val isExpanded = key in expandedKeys
            result.add(
                CollectionTreeNode(
                    collection = child.collection,
                    directItemCount = child.directItemCount,
                    recursiveItemCount = recursiveItemKeys(key, HashSet(), 0).size,
                    depth = depth,
                    hasChildren = hasChildren,
                    isExpanded = isExpanded
                )
            )
            if (hasChildren && isExpanded) {
                dfs(key, depth + 1)
            }
        }
    }

    dfs(parentKey = null, depth = 0)
    return result
}
