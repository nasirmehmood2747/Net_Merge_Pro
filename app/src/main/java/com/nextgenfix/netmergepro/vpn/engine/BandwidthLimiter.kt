package com.nextgenfix.netmergepro.vpn.engine

import kotlin.math.min

/**
 * Thread-safe token-bucket rate limiter supporting independent upload/download bytes/sec limits.
 *
 * Deadlock-safety invariants:
 * - Always bypassed for DNS/control traffic by callers.
 * - Never exceeds [maxWaitMsPerAcquire] on a single call so session teardown stays responsive.
 * - Returns early if [isCancelled] becomes true.
 */
class TokenBucket(
    @Volatile var bytesPerSecond: Long,
    private val clockNanos: () -> Long = { System.nanoTime() },
    private val sleeperMs: (Long) -> Unit = { Thread.sleep(it) },
    private val maxWaitMsPerAcquire: Long = DEFAULT_MAX_WAIT_MS
) {
    private val lock = Any()
    private var availableTokens: Double = burstCapacity(bytesPerSecond)
    private var lastRefillNanos: Long = clockNanos()

    fun updateRate(newBytesPerSecond: Long) = synchronized(lock) {
        bytesPerSecond = newBytesPerSecond.coerceAtLeast(0L)
        availableTokens = min(availableTokens, burstCapacity(bytesPerSecond))
        lastRefillNanos = clockNanos()
    }

    /**
     * Paces [byteCount] bytes according to the configured rate.
     * Returns actual delay slept in milliseconds (0 if tokens were already available or unlimited).
     */
    fun acquire(byteCount: Int, isCancelled: () -> Boolean = { false }): Long {
        if (byteCount <= 0) return 0L
        val startMs = clockNanos() / 1_000_000L
        var totalSleptMs = 0L

        while (!isCancelled()) {
            val sleepMs: Long = synchronized(lock) {
                val rate = bytesPerSecond
                if (rate <= 0L) return totalSleptMs

                val now = clockNanos()
                val elapsedSec = ((now - lastRefillNanos).coerceAtLeast(0L)) / 1_000_000_000.0
                if (elapsedSec > 0.0) {
                    val capacity = burstCapacity(rate)
                    availableTokens = min(capacity, availableTokens + elapsedSec * rate)
                    lastRefillNanos = now
                }

                if (availableTokens >= byteCount.toDouble()) {
                    availableTokens -= byteCount.toDouble()
                    return totalSleptMs
                }

                val deficit = byteCount.toDouble() - availableTokens
                val neededMs = ((deficit / rate) * 1000.0).toLong().coerceAtLeast(1L)
                val remainingBudget = (maxWaitMsPerAcquire - ((now / 1_000_000L) - startMs))
                if (remainingBudget <= 0L) {
                    // Drain available tokens cleanly without deadlocking the session thread.
                    availableTokens = 0.0
                    return totalSleptMs
                }
                min(neededMs, remainingBudget)
            }

            try {
                sleeperMs(sleepMs)
                totalSleptMs += sleepMs
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return totalSleptMs
            }
        }
        return totalSleptMs
    }

    private fun burstCapacity(rate: Long): Double {
        if (rate <= 0L) return 0.0
        // Allow up to 0.25s burst or 4KB minimum so standard TCP segments don't stall.
        return maxOf(MIN_BURST_BYTES, rate * 0.25)
    }

    companion object {
        private const val MIN_BURST_BYTES = 4_096.0
        const val DEFAULT_MAX_WAIT_MS = 250L
    }
}

/**
 * Registry of independent per-scope token buckets (per-rule, per-app, or global)
 * ensuring separate upload and download shaping without blocking the TUN reader thread.
 */
class BandwidthLimiter(
    private val clockNanos: () -> Long = { System.nanoTime() },
    private val sleeperMs: (Long) -> Unit = { Thread.sleep(it) }
) {
    private val uploadBuckets = java.util.concurrent.ConcurrentHashMap<String, TokenBucket>()
    private val downloadBuckets = java.util.concurrent.ConcurrentHashMap<String, TokenBucket>()

    fun paceUpload(
        scopeKey: String,
        limitBytesPerSec: Long?,
        byteCount: Int,
        isDns: Boolean,
        isCancelled: () -> Boolean = { false }
    ): Long {
        if (isDns || limitBytesPerSec == null || limitBytesPerSec <= 0L) return 0L
        val bucket = uploadBuckets.compute(scopeKey) { _, existing ->
            if (existing == null) {
                TokenBucket(limitBytesPerSec, clockNanos, sleeperMs)
            } else {
                if (existing.bytesPerSecond != limitBytesPerSec) existing.updateRate(limitBytesPerSec)
                existing
            }
        } ?: return 0L
        return bucket.acquire(byteCount, isCancelled)
    }

    fun paceDownload(
        scopeKey: String,
        limitBytesPerSec: Long?,
        byteCount: Int,
        isDns: Boolean,
        isCancelled: () -> Boolean = { false }
    ): Long {
        if (isDns || limitBytesPerSec == null || limitBytesPerSec <= 0L) return 0L
        val bucket = downloadBuckets.compute(scopeKey) { _, existing ->
            if (existing == null) {
                TokenBucket(limitBytesPerSec, clockNanos, sleeperMs)
            } else {
                if (existing.bytesPerSecond != limitBytesPerSec) existing.updateRate(limitBytesPerSec)
                existing
            }
        } ?: return 0L
        return bucket.acquire(byteCount, isCancelled)
    }

    fun clear() {
        uploadBuckets.clear()
        downloadBuckets.clear()
    }
}
