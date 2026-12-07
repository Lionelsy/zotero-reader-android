package io.github.lionelsy.zoteroreader.data.db

/**
 * The one-time FTS rebuild that fills `item_fts.creatorsText` after the v4 schema upgrade.
 *
 * [AppDatabase.MIGRATION_3_4] recreates `item_fts` and can only copy the columns SQLite can read
 * back, so `creatorsText` starts empty and existing papers cannot be found by a second or third
 * author until the full author list has been indexed. The rebuild must not wait for the user to
 * sync again: the Application runs it on a background thread after the database is open, once.
 *
 * Kept free of Android and Room types so the decision and the once-only bookkeeping run on the JVM.
 */
internal object FtsCreatorsIndexUpgrade {

    /**
     * Whether the upgrade really has rows to re-index. A fresh install (or a library the user just
     * cleared) has nothing in `item_fts`; its first sync writes `creatorsText` through the normal
     * incremental path, so an empty full rebuild would only cost time.
     */
    fun needsRebuild(markerRecorded: Boolean, activeItemCount: Int): Boolean =
        !markerRecorded && activeItemCount > 0

    /**
     * Runs the upgrade at most once. The marker is written only after [rebuild] returns, so a
     * failed rebuild (the exception propagates) leaves it unset and the next launch retries. When
     * there is nothing to rebuild the marker is still written: the fresh-install case has already
     * satisfied the upgrade, and marking it keeps every later launch from querying an empty index
     * to decide again.
     */
    suspend fun runOnce(
        markerRecorded: Boolean,
        activeItemCount: suspend () -> Int,
        rebuild: suspend () -> Unit,
        recordDone: () -> Unit
    ) {
        if (markerRecorded) return
        if (needsRebuild(markerRecorded, activeItemCount())) {
            rebuild()
        }
        recordDone()
    }
}
