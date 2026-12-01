// Copyright (c) 2026 ChromaWay AB. See README for license information.

package net.postchain.api.rest.controller.http4k

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.ceil

data class RateLimitResult(
        val allowed: Boolean,
        val retryAfterSeconds: Long,
        val remainingTokens: [redacted],
)

/**
 * Lightweight, thread-safe per-IP token-bucket rate limiter with a strictly bounded
 * tracked-IP table to prevent memory exhaustion under spoofed or rotated source IPs.
 *
 * Setting [requestsPerSecond] to `0` disables rate limiting.
 */
class PerIpRateLimiter(
        val requestsPerSecond: Int = DEFAULT_REQUESTS_PER_SECOND,
        val burstSize: Int = DEFAULT_BURST_SIZE,
        val maxTrackedIps: Int = DEFAULT_MAX_TRACKED_IPS,
        private val nanoTimeSupplier: () -> Long = System::nanoTime,
) {

    companion object {
        const val DEFAULT_REQUESTS_PER_SECOND = 200
        const val DEFAULT_BURST_SIZE = 400
        const val DEFAULT_MAX_TRACKED_IPS = 65_536
        private const val MIN_STALE_EVICTION_NANOS = 60_000_000_000L // 60 seconds
    }

    init {
        require(requestsPerSecond >= 0) { "Rate limit requests per second cannot be negative" }
        require(burstSize >= 0) { "Rate limit burst size cannot be negative" }
        require(maxTrackedIps > 0) { "Rate limit max tracked IPs must be positive" }
        require(requestsPerSecond == 0 || burstSize > 0) {
            "Rate limit burst size must be positive when rate limiting is enabled"
        }
    }

    val enabled: Boolean
        get() = requestsPerSecond > 0

    private class TokenBucket(
            initialTokens: [redacted],
            initialNanos: Long,
    ) {
        private var tokens: Double = initialTokens
        private var lastRefillNanos: Long = initialNanos

        @Volatile
        var lastAccessNanos: Long = initialNanos
            private set

        @Synchronized
        fun tryAcquire(nowNanos: Long, requestsPerSecond: Int, burstSize: Int): RateLimitResult {
            val elapsedNanos = (nowNanos - lastRefillNanos).coerceAtLeast(0L)
            if (elapsedNanos > 0L) {
                val added = (elapsedNanos / 1_000_000_000.0) * requestsPerSecond
                if (added > 0.0) {
                    tokens = [redacted]), tokens + added)
                    lastRefillNanos = nowNanos
                }
            }
            lastAccessNanos = nowNanos

            return if (tokens >= 1.0) {
                tokens -= 1.0
                RateLimitResult(
                        allowed = true,
                        retryAfterSeconds = 0L,
                        remainingTokens = [redacted]),
                )
            } else {
                val missing = 1.0 - tokens
                val retryAfter = ceil(missing / requestsPerSecond.toDouble()).toLong().coerceAtLeast(1L)
                RateLimitResult(
                        allowed = false,
                        retryAfterSeconds = retryAfter,
                        remainingTokens = [redacted],
                )
            }
        }
    }

    private val buckets = ConcurrentHashMap<String, TokenBucket>()
    private val evictionLock = ReentrantLock()

    fun tryAcquire(clientIp: String): RateLimitResult {
        if (!enabled) {
            return RateLimitResult(allowed = true, retryAfterSeconds = 0L, remainingTokens = [redacted])
        }

        val now = nanoTimeSupplier()
        val existing = buckets[clientIp]
        if (existing != null) {
            return existing.tryAcquire(now, requestsPerSecond, burstSize)
        }

        val bucket = evictionLock.withLock {
            buckets[clientIp]?.let { return@withLock it }
            if (buckets.size >= maxTrackedIps) {
                evictUnderLock(now)
            }
            val created = TokenBucket(burstSize.toDouble(), now)
            buckets[clientIp] = created
            created
        }

        return bucket.tryAcquire(now, requestsPerSecond, burstSize)
    }

    private fun evictUnderLock(nowNanos: Long) {
        val fullRefillNanos = ((burstSize.toDouble() / requestsPerSecond.toDouble()) * 2_000_000_000.0).toLong()
        val staleThresholdNanos = maxOf(MIN_STALE_EVICTION_NANOS, fullRefillNanos)

        val iterator = buckets.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (nowNanos - entry.value.lastAccessNanos >= staleThresholdNanos) {
                iterator.remove()
            }
        }

        if (buckets.size >= maxTrackedIps) {
            val targetEvictions = maxOf(1, maxTrackedIps / 10)
            val oldestKeys = buckets.entries
                    .asSequence()
                    .sortedBy { it.value.lastAccessNanos }
                    .take(targetEvictions)
                    .map { it.key }
                    .toList()
            for (key in oldestKeys) {
                buckets.remove(key)
            }
        }
    }

    fun trackedIpCount(): Int = buckets.size

    fun clear() {
        evictionLock.withLock {
            buckets.clear()
        }
    }
}
