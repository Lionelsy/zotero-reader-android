package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.domain.UNLIMITED_CACHE_LIMIT_BYTES

/**
 * Shared cache-budget arithmetic for collection prefetch and translation batch preflight.
 *
 * Keeping this in one pure object guarantees both planners report the same current/available
 * bytes, unlimited handling and confirmation budget.
 */
data class CacheBudgetComputation(
    val currentCacheBytes: Long,
    val cacheLimitBytes: Long,
    val availableCacheBytes: Long,
    val exceedsCacheLimit: Boolean,
    val downloadBudgetBytes: Long?
)

object CacheBudgetEstimator {
    /** Adds [value] to [current] with saturation at [Long.MAX_VALUE]. */
    fun addSaturated(current: Long, value: Long): Long {
        val safeValue = value.coerceAtLeast(0L)
        return if (safeValue > Long.MAX_VALUE - current) Long.MAX_VALUE else current + safeValue
    }

    fun compute(
        estimatedDownloadBytes: Long,
        currentCacheBytes: Long,
        cacheLimitBytes: Long
    ): CacheBudgetComputation {
        val isUnlimited = cacheLimitBytes <= 0L || cacheLimitBytes >= UNLIMITED_CACHE_LIMIT_BYTES
        val available = if (isUnlimited) {
            Long.MAX_VALUE
        } else {
            (cacheLimitBytes - currentCacheBytes).coerceAtLeast(0L)
        }
        val estimate = estimatedDownloadBytes.coerceAtLeast(0L)
        return CacheBudgetComputation(
            currentCacheBytes = currentCacheBytes,
            cacheLimitBytes = cacheLimitBytes,
            availableCacheBytes = available,
            exceedsCacheLimit = !isUnlimited && estimate > available,
            downloadBudgetBytes = if (isUnlimited) null else available
        )
    }

    /** Clamps a previously confirmed budget to the cache space free at execution time. */
    fun clampToFreeNow(
        requestedBudgetBytes: Long?,
        currentCacheBytes: Long,
        cacheLimitBytes: Long
    ): Long? = requestedBudgetBytes?.let { requested ->
        val isUnlimited = cacheLimitBytes <= 0L || cacheLimitBytes >= UNLIMITED_CACHE_LIMIT_BYTES
        if (isUnlimited) {
            requested
        } else {
            minOf(requested, (cacheLimitBytes - currentCacheBytes).coerceAtLeast(0L))
        }
    }
}
