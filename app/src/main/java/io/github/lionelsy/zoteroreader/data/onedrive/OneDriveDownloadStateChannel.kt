package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.domain.CacheNotice
import io.github.lionelsy.zoteroreader.domain.CacheNoticeKind
import io.github.lionelsy.zoteroreader.domain.DownloadState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

internal class OneDriveDownloadStateChannel {
    private val _downloadStates = MutableStateFlow<Map<String, DownloadState>>(emptyMap())
    val downloadStates: StateFlow<Map<String, DownloadState>> = _downloadStates.asStateFlow()

    private val _noteImageRevision = MutableStateFlow(0L)
    val noteImageRevision: StateFlow<Long> = _noteImageRevision.asStateFlow()

    /**
     * Signals that local note image bytes or attachment metadata may have changed (cache wipe,
     * eviction, sync, account switch, foreground resume). Only bumps an in-memory revision; it
     * never downloads, syncs or writes anything.
     */
    fun invalidateNoteImageState() {
        _noteImageRevision.update { it + 1L }
    }

    /**
     * Why a download is currently waiting (Retry-After/backoff) plus the remaining time. This is
     * the additive channel behind "不要只显示 Downloading(0,-1)": the UI can render
     * [DownloadWaitNotice.label] without parsing a `Downloading` state whose numbers mean "unknown".
     * Entries are cleared as soon as the download publishes a terminal state or the wait ends.
     */
    private val _downloadWaitNotices = MutableStateFlow<Map<String, DownloadWaitNotice>>(emptyMap())
    val downloadWaitNotices: StateFlow<Map<String, DownloadWaitNotice>> =
        _downloadWaitNotices.asStateFlow()

    private val _cacheNotices = MutableStateFlow<List<CacheNotice>>(emptyList())
    val cacheNotices: StateFlow<List<CacheNotice>> = _cacheNotices.asStateFlow()
    private val nextNoticeId = AtomicLong(1L)

    fun consumeNotice(id: Long) {
        _cacheNotices.update { current -> current.filterNot { it.id == id } }
    }

    internal fun postNotice(attachmentKey: String, kind: CacheNoticeKind) {
        _cacheNotices.update { current ->
            // The same attachment + kind is one pending notice: repeated offline opens of the
            // same stale copy must not stack copies in the queue. Once consumed, a later open may
            // post it again.
            if (current.any { it.attachmentKey == attachmentKey && it.kind == kind }) {
                current
            } else {
                current + CacheNotice(nextNoticeId.getAndIncrement(), attachmentKey, kind)
            }
        }
    }

    /** Last successful resolution per attachment, for prefetch accounting only. */
    private val resolutionSources = ConcurrentHashMap<String, AttachmentResolutionSource>()

    fun lastResolutionSource(attachmentKey: String): AttachmentResolutionSource? =
        resolutionSources[attachmentKey]

    internal fun recordResolutionSource(attachmentKey: String, source: AttachmentResolutionSource) {
        resolutionSources[attachmentKey] = source
    }

    internal fun stateOf(attachmentKey: String): DownloadState? = _downloadStates.value[attachmentKey]

    internal fun updateState(attachmentKey: String, state: DownloadState) {
        _downloadStates.update { current ->
            if (state is DownloadState.Idle) {
                current - attachmentKey
            } else {
                current + (attachmentKey to state)
            }
        }
        // A terminal state means there is no wait to describe any more.
        if (state !is DownloadState.Downloading) {
            clearWaitNotice(attachmentKey)
        }
    }

    internal fun publishWaitNotice(notice: DownloadWaitNotice) {
        _downloadWaitNotices.update { current -> current + (notice.attachmentKey to notice) }
    }

    internal fun clearWaitNotice(attachmentKey: String) {
        _downloadWaitNotices.update { current ->
            if (attachmentKey in current) current - attachmentKey else current
        }
    }

    /**
     * Drops `Cached` states for files that no longer exist. [attachmentKeys] comes from a cache
     * operation that just deleted files; a key whose file still reads (e.g. re-downloaded
     * concurrently) keeps its state.
     */
    fun invalidateCachedStates(attachmentKeys: Collection<String>) {
        if (attachmentKeys.isEmpty()) return
        val keys = attachmentKeys.toSet()
        _downloadStates.update { current ->
            val stale = current.filter { (key, state) ->
                key in keys && state is DownloadState.Cached && !isReadableCachedFile(state.localFile)
            }.keys
            if (stale.isEmpty()) current else current - stale
        }
    }

    /** Re-probes every `Cached` entry; called from an IO context by the ViewModel. */
    fun dropUnreadableCachedStates() {
        val stale = _downloadStates.value.filter { (_, state) ->
            state is DownloadState.Cached && !isReadableCachedFile(state.localFile)
        }.keys
        if (stale.isNotEmpty()) {
            _downloadStates.update { current -> current - stale }
        }
    }

    /** Applies an offline-truth scan result without re-probing files. */
    fun dropCachedStates(unreadableStates: Collection<DownloadState.Cached>) {
        if (unreadableStates.isEmpty()) return
        _downloadStates.update { current -> dropCachedStatesFrom(current, unreadableStates) }
    }
}
