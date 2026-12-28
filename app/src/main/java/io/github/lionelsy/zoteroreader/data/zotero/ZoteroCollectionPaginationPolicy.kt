package io.github.lionelsy.zoteroreader.data.zotero

internal enum class CollectionPageTermination {
    REAL_LAST_PAGE,
    NOT_MODIFIED_FIRST_PAGE,
    EMPTY_PAGE_DRIFT,
    PAGE_CAP_TRUNCATED,
    DECODE_LOSS,
    DUPLICATE_KEYS,
    HEADER_VERSION_DRIFT,
    TOTAL_RESULTS_DRIFT,
    LATER_PAGE_NOT_MODIFIED,
    PAGE_SIZE_EXCEEDED
}

/** Fixed ASCII labels for diagnostics without relying on enum `.name` reflection. */
internal fun CollectionPageTermination.diagnosticLabel(): String = when (this) {
    CollectionPageTermination.REAL_LAST_PAGE -> "REAL_LAST_PAGE"
    CollectionPageTermination.NOT_MODIFIED_FIRST_PAGE -> "NOT_MODIFIED_FIRST_PAGE"
    CollectionPageTermination.EMPTY_PAGE_DRIFT -> "EMPTY_PAGE_DRIFT"
    CollectionPageTermination.PAGE_CAP_TRUNCATED -> "PAGE_CAP_TRUNCATED"
    CollectionPageTermination.DECODE_LOSS -> "DECODE_LOSS"
    CollectionPageTermination.DUPLICATE_KEYS -> "DUPLICATE_KEYS"
    CollectionPageTermination.HEADER_VERSION_DRIFT -> "HEADER_VERSION_DRIFT"
    CollectionPageTermination.TOTAL_RESULTS_DRIFT -> "TOTAL_RESULTS_DRIFT"
    CollectionPageTermination.LATER_PAGE_NOT_MODIFIED -> "LATER_PAGE_NOT_MODIFIED"
    CollectionPageTermination.PAGE_SIZE_EXCEEDED -> "PAGE_SIZE_EXCEEDED"
}

internal data class CollectionPageObservation(
    val offset: Int,
    val rawCount: Int,
    val validKeys: List<String>,
    val headerVersion: Long?,
    val totalResults: Int?,
    val notModified: Boolean = false
)

/**
 * Attempt-local pagination state. `seenKeys` is an attempt-owned mutable accumulator:
 * `observe` adds a page's keys only after every validation has passed, avoiding an O(n^2)
 * immutable-set copy per page, and never touches global state.
 */
internal data class CollectionAttemptState(
    val pageCap: Int,
    val nextOffset: Int = 0,
    val pagesFetched: Int = 0,
    val targetHeaderVersion: Long? = null,
    val expectedTotal: Int? = null,
    val seenKeys: MutableSet<String> = LinkedHashSet(),
    val lastRawCount: Int = 0
)

internal sealed interface CollectionPaginationStep {
    data class Continue(val state: CollectionAttemptState) : CollectionPaginationStep
    data class Finished(
        val state: CollectionAttemptState,
        val termination: CollectionPageTermination,
        val completed: Boolean,
        val defects: Set<CollectionPageTermination>
    ) : CollectionPaginationStep
}

internal object ZoteroCollectionPaginationPolicy {
    fun initial(pageCap: Int): CollectionAttemptState {
        require(pageCap > 0) { "pageCap must be positive" }
        return CollectionAttemptState(pageCap = pageCap)
    }

    fun observe(
        state: CollectionAttemptState,
        page: CollectionPageObservation,
        pageLimit: Int
    ): CollectionPaginationStep {
        require(pageLimit > 0) { "pageLimit must be positive" }
        val pages = state.pagesFetched + 1
        if (page.notModified) {
            return if (page.offset == 0) {
                CollectionPaginationStep.Finished(
                    state = state.copy(
                        pagesFetched = pages,
                        targetHeaderVersion = state.targetHeaderVersion ?: page.headerVersion
                    ),
                    termination = CollectionPageTermination.NOT_MODIFIED_FIRST_PAGE,
                    completed = true,
                    defects = emptySet()
                )
            } else {
                CollectionPaginationStep.Finished(
                    state = state.copy(pagesFetched = pages),
                    termination = CollectionPageTermination.LATER_PAGE_NOT_MODIFIED,
                    completed = false,
                    defects = linkedSetOf(CollectionPageTermination.LATER_PAGE_NOT_MODIFIED)
                )
            }
        }
        val defects = linkedSetOf<CollectionPageTermination>()
        val pageHeader = page.headerVersion
        var targetHeader = state.targetHeaderVersion
        if (targetHeader == null) {
            targetHeader = pageHeader
        } else if (pageHeader == null || pageHeader != targetHeader) {
            defects += CollectionPageTermination.HEADER_VERSION_DRIFT
        }
        val pageTotal = page.totalResults
        if (pageTotal != null && pageTotal < 0) {
            defects += CollectionPageTermination.TOTAL_RESULTS_DRIFT
        }
        var expectedTotal = state.expectedTotal
        if (expectedTotal == null && pageTotal != null && pageTotal >= 0) {
            expectedTotal = pageTotal
        } else if (expectedTotal != null && pageTotal != null && pageTotal != expectedTotal) {
            defects += CollectionPageTermination.TOTAL_RESULTS_DRIFT
        }
        val validKeys = page.validKeys.filter { it.isNotBlank() }
        val duplicateKeys = validKeys.size != validKeys.toSet().size ||
            validKeys.any { it in state.seenKeys }
        if (duplicateKeys) {
            defects += CollectionPageTermination.DUPLICATE_KEYS
        }
        val decodeDropped = page.rawCount - validKeys.size
        if (decodeDropped > 0) {
            defects += CollectionPageTermination.DECODE_LOSS
        }
        if (page.rawCount > pageLimit) {
            defects += CollectionPageTermination.PAGE_SIZE_EXCEEDED
        }
        if (defects.isNotEmpty()) {
            return CollectionPaginationStep.Finished(
                state = state.copy(
                    pagesFetched = pages,
                    targetHeaderVersion = targetHeader,
                    expectedTotal = expectedTotal
                ),
                termination = defects.first(),
                completed = false,
                defects = defects.toSet()
            )
        }
        val baseState = state.copy(
            pagesFetched = pages,
            nextOffset = page.offset + page.rawCount,
            targetHeaderVersion = targetHeader,
            expectedTotal = expectedTotal,
            lastRawCount = page.rawCount
        )
        if (page.rawCount == 0) {
            val incomplete = when {
                expectedTotal != null -> state.seenKeys.size != expectedTotal
                else -> page.offset > 0 && state.lastRawCount < pageLimit
            }
            return if (incomplete) {
                CollectionPaginationStep.Finished(
                    state = baseState,
                    termination = CollectionPageTermination.EMPTY_PAGE_DRIFT,
                    completed = false,
                    defects = linkedSetOf(CollectionPageTermination.EMPTY_PAGE_DRIFT)
                )
            } else {
                CollectionPaginationStep.Finished(
                    state = baseState,
                    termination = CollectionPageTermination.REAL_LAST_PAGE,
                    completed = true,
                    defects = emptySet()
                )
            }
        }
        state.seenKeys.addAll(validKeys)
        if (expectedTotal != null && page.offset + page.rawCount >= expectedTotal) {
            return if (state.seenKeys.size == expectedTotal) {
                CollectionPaginationStep.Finished(
                    state = baseState,
                    termination = CollectionPageTermination.REAL_LAST_PAGE,
                    completed = true,
                    defects = emptySet()
                )
            } else {
                CollectionPaginationStep.Finished(
                    state = baseState,
                    termination = CollectionPageTermination.TOTAL_RESULTS_DRIFT,
                    completed = false,
                    defects = linkedSetOf(CollectionPageTermination.TOTAL_RESULTS_DRIFT)
                )
            }
        }
        if (expectedTotal == null && page.rawCount < pageLimit) {
            return CollectionPaginationStep.Finished(
                state = baseState,
                termination = CollectionPageTermination.REAL_LAST_PAGE,
                completed = true,
                defects = emptySet()
            )
        }
        if (pages >= state.pageCap) {
            return CollectionPaginationStep.Finished(
                state = baseState,
                termination = CollectionPageTermination.PAGE_CAP_TRUNCATED,
                completed = false,
                defects = linkedSetOf(CollectionPageTermination.PAGE_CAP_TRUNCATED)
            )
        }
        return CollectionPaginationStep.Continue(baseState)
    }
}
