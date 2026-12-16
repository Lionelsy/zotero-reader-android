package io.github.lionelsy.zoteroreader.sync

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri

/** One persisted SAF grant as the wipe needs to see it: which URI, and for what. */
internal data class SafGrant(val uri: String, val isRead: Boolean, val isWrite: Boolean)

private const val CONTENT_SCHEME = "content://"

/**
 * The grants the "clear all data" wipe releases, each with exactly the flags it was taken with.
 *
 * The saved mirror URI is released even when it is not among the persisted grants any more: a
 * grant the system has already dropped costs nothing to release again, and one that is missing
 * from the list for any other reason must not survive the wipe. A mirror path that is not a
 * `content://` URI is a plain local path and holds no grant to release.
 *
 * Works on URI strings so that the decision is unit-tested without Android; the callers only
 * carry it out.
 */
internal fun safGrantsToRelease(savedMirrorUri: String, persisted: List<SafGrant>): List<Pair<String, Int>> {
    val releases = LinkedHashMap<String, Int>()
    fun add(uri: String, flags: Int) {
        releases[uri] = (releases[uri] ?: 0) or flags
    }
    if (savedMirrorUri.startsWith(CONTENT_SCHEME, ignoreCase = true)) {
        add(savedMirrorUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    for (grant in persisted) {
        val flags = (if (grant.isRead) Intent.FLAG_GRANT_READ_URI_PERMISSION else 0) or
            (if (grant.isWrite) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
        if (flags != 0) add(grant.uri, flags)
    }
    return releases.map { (uri, flags) -> uri to flags }
}

/** Carries out the release decision; a grant the system no longer knows costs nothing to drop. */
private fun releasePersistedSafGrants(resolver: ContentResolver, releases: List<Pair<String, Int>>) {
    for ((uri, flags) in releases) {
        runCatching { resolver.releasePersistableUriPermission(Uri.parse(uri), flags) }
    }
}

/**
 * Releases every persisted SAF grant the app holds: the saved mirror's, and any other (a folder
 * picked earlier and replaced, whose grant the system never took back). The wipe calls this only
 * after its writers were stopped, so no open copy stream outlives the revocation.
 */
internal fun releaseAllPersistedSafPermissions(resolver: ContentResolver, savedMirrorUri: String) {
    val persisted = runCatching { resolver.persistedUriPermissions }.getOrNull().orEmpty()
    val grants = persisted.map { SafGrant(it.uri.toString(), it.isReadPermission, it.isWritePermission) }
    releasePersistedSafGrants(resolver, safGrantsToRelease(savedMirrorUri, grants))
}

/**
 * Releases the one read grant taken for a freshly picked mirror folder that the probe rejected.
 *
 * The rejected pick never becomes the configured folder, so nothing else may be released: only
 * that URI, and only the read flag the mirror takes. Reuses [safGrantsToRelease] so a plain path
 * and the scheme check follow the same rules as the wipe.
 */
internal fun releasePersistedSafGrant(resolver: ContentResolver, uriString: String) {
    releasePersistedSafGrants(
        resolver,
        safGrantsToRelease(savedMirrorUri = uriString, persisted = emptyList())
    )
}
