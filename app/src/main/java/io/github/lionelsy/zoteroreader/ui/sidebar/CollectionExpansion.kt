package io.github.lionelsy.zoteroreader.ui.sidebar

import io.github.lionelsy.zoteroreader.data.db.CollectionWithCount
import io.github.lionelsy.zoteroreader.ui.MainViewModel

/**
 * Expansion policy for the sidebar collection tree (pure Kotlin).
 *
 * Effective expansion = (defaults − explicitly collapsed) + explicitly pinned-expanded, where the
 * default set is "every top-level collection that has children". That keeps the first level of a
 * freshly synced library visible while honouring the user's own expand / collapse choices across
 * processes once [collapsed] / [pinned] are persisted by the caller.
 */
internal object CollectionExpansion {

    /** New state to persist after a user action. */
    data class Change(
        val collapsed: Set<String>,
        val pinned: Set<String>
    )

    /** Top-level collections that have children (nested parents are intentionally excluded). */
    fun defaultExpandedKeys(entries: List<CollectionWithCount>): Set<String> {
        // Only the tree shape matters here; the badge counts are not read.
        return MainViewModel.buildVisibleCollectionTree(entries, emptySet(), emptyList())
            .filter { it.hasChildren }
            .mapTo(HashSet()) { it.collection.key }
    }

    /** Keys currently expanded. Keys that no longer exist are ignored. */
    fun resolveExpandedKeys(
        entries: List<CollectionWithCount>,
        collapsed: Set<String>,
        pinned: Set<String>
    ): Set<String> {
        val allKeys = entries.mapTo(HashSet()) { it.collection.key }
        return (defaultExpandedKeys(entries) - collapsed) + pinned.intersect(allKeys)
    }

    /** [expandedNow] is the node's current effective state; returns the state to persist. */
    fun toggle(
        expandedNow: Boolean,
        collapsed: Set<String>,
        pinned: Set<String>,
        key: String
    ): Change {
        return if (expandedNow) {
            Change(collapsed = collapsed + key, pinned = pinned - key)
        } else {
            Change(collapsed = collapsed - key, pinned = pinned + key)
        }
    }

    /** Force-expands [keys] (used to reveal the ancestor chain of a collection jumped to). */
    fun expand(
        keys: Collection<String>,
        collapsed: Set<String>,
        pinned: Set<String>
    ): Change {
        return Change(collapsed = collapsed - keys, pinned = pinned + keys)
    }
}
