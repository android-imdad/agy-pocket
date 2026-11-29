package io.github.androidimdad.agypocket.net

import kotlin.random.Random

/**
 * Exponential reconnect backoff with "equal jitter".
 *
 * Attempt n (0-based) has a ceiling of `min(cap, base * 2^n)`; the returned delay is
 * uniformly distributed in `[ceiling / 2, ceiling]`. Half of the ceiling is fixed so
 * delays still grow, and the random half spreads phones that lost the Mac at the same
 * moment. [reset] goes back to the first attempt after a successful connection.
 *
 * Not thread-safe; each connection owns one instance.
 */
class Backoff(
    private val baseMillis: Long = 1_000,
    private val capMillis: Long = 60_000,
    /** Returns a value in [0, 1]. Injected so tests can pin the jitter. */
    private val random: () -> Double = { Random.nextDouble() },
) {
    init {
        require(baseMillis > 0) { "baseMillis must be positive" }
        require(capMillis >= baseMillis) { "capMillis must be >= baseMillis" }
    }

    /** Number of delays handed out since the last [reset]. */
    var attempt: Int = 0
        private set

    /** The upper bound for the delay of [attempt] (before jitter). */
    fun ceilingMillis(attempt: Int): Long {
        var ceiling = baseMillis
        repeat(attempt.coerceAtMost(MAX_DOUBLINGS)) {
            if (ceiling >= capMillis) return capMillis
            ceiling *= 2
        }
        return ceiling.coerceAtMost(capMillis)
    }

    fun nextDelayMillis(): Long {
        val ceiling = ceilingMillis(attempt)
        if (attempt < MAX_DOUBLINGS) attempt++
        val half = ceiling / 2
        val r = random().coerceIn(0.0, 1.0)
        return half + Math.round((ceiling - half) * r)
    }

    fun reset() {
        attempt = 0
    }

    private companion object {
        /** Enough doublings to reach any sane cap without overflowing a Long. */
        const val MAX_DOUBLINGS = 40
    }
}
