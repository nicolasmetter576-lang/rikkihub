package me.rerere.ai.provider.stream

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import me.rerere.ai.provider.providers.devin.DevinApiException
import me.rerere.ai.util.HttpException
import java.io.IOException

/** Rate-limit (HTTP 429/503) retry policy. */
data class RateLimitRetryPolicy(
    val maxRetries: Int = 5,
    val baseDelayMillis: Long = 2_000L,
    val maxDelayMillis: Long = 30_000L,
)

data class RateLimitedStatus(
    val statusCode: Int,
    val retryAfterMillis: Long?,
)

/**
 * Walks up to 8 causes looking for HTTP 429/503 ([HttpException] or [DevinApiException]).
 * Returns null immediately if any error in the chain matches [isNonRetryable].
 */
fun rateLimitedStatus(
    error: Throwable,
    isNonRetryable: (Throwable) -> Boolean = { false },
): RateLimitedStatus? {
    val chain = generateSequence(error) { it.cause }.take(8).toList()
    if (chain.any(isNonRetryable)) return null
    return chain.firstNotNullOfOrNull { cause ->
        when (cause) {
            is HttpException -> cause.statusCode?.let { RateLimitedStatus(it, cause.retryAfterMillis) }
            is DevinApiException -> RateLimitedStatus(cause.statusCode, null)
            else -> null
        }
    }?.takeIf { it.statusCode == 429 || it.statusCode == 503 }
}

/**
 * Computes the wait delay in milliseconds for a rate-limited retry attempt.
 * Prefers `Retry-After` when present, otherwise exponential backoff, clamped to `[0, maxDelayMillis]`.
 */
fun computeRateLimitDelayMs(
    policy: RateLimitRetryPolicy,
    limited: RateLimitedStatus,
    retries: Int,
): Long {
    val cap = policy.maxDelayMillis.coerceAtLeast(0L)
    val backoff = when {
        policy.baseDelayMillis <= 0L -> 0L
        retries >= 62 -> cap
        else -> {
            val shift = retries.coerceAtLeast(0)
            val factor = 1L shl shift
            if (policy.baseDelayMillis > Long.MAX_VALUE / factor) cap else policy.baseDelayMillis * factor
        }
    }
    return (limited.retryAfterMillis ?: backoff).coerceIn(0L, cap)
}

/** Transient network ([IOException]) exponential backoff retry policy. */
data class NetworkRetryPolicy(
    val maxRetries: Int = 3,
    val initialDelayMs: Long = 1_000L,
)

/**
 * Checks whether a failed attempt should be retried as a transient network error.
 * Always calls `currentCoroutineContext().ensureActive()` first so cancellation-induced
 * socket closures are never mistaken for transient network failures.
 */
suspend fun shouldRetryNetwork(
    error: Throwable,
    retryCount: Int,
    policy: NetworkRetryPolicy = NetworkRetryPolicy(),
    enabled: Boolean = true,
): Boolean {
    currentCoroutineContext().ensureActive()
    return enabled && error is IOException && retryCount < policy.maxRetries
}

/** Computes the exponential backoff delay in milliseconds for network retry [retryCount] (0-based). */
fun computeNetworkRetryDelayMs(
    policy: NetworkRetryPolicy,
    retryCount: Int,
): Long {
    if (policy.initialDelayMs <= 0L) return 0L
    val shift = retryCount.coerceIn(0, 30)
    val factor = 1L shl shift
    return if (policy.initialDelayMs > Long.MAX_VALUE / factor) {
        Long.MAX_VALUE
    } else {
        policy.initialDelayMs * factor
    }
}
