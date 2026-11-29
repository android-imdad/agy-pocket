package io.github.androidimdad.agypocket.service

/**
 * When [ConnectionService] holds its partial wake lock. Free of Android types so it runs
 * on the JVM in unit tests.
 *
 * In deep Doze the CPU sleeps, so a coroutine `delay()` before the next reconnect attempt
 * can last until the next maintenance window. While a Mac is disconnected and the app is
 * reconnecting to it, the service keeps the CPU awake, but for at most [capMillis] in
 * total per outage: an outage starts when some Mac begins reconnecting and ends when no
 * Mac is reconnecting any more (all connected, or the rest blocked or rate-limited).
 * After the cap the service relies on network callbacks and the next connect attempt,
 * and does not take the lock again until the outage ends. The lock is also taken with a
 * hard timeout of the remaining budget, so a missed update cannot keep it.
 */
class ReconnectWakePolicy(private val capMillis: Long = DEFAULT_CAP_MILLIS) {
    sealed interface Decision {
        /** Take the lock, with this hard timeout. */
        data class Acquire(val timeoutMillis: Long) : Decision

        data object Release : Decision

        data object Keep : Decision
    }

    private var outageStart: Long? = null
    private var held = false

    /**
     * [reconnecting]: some Mac is disconnected and a reconnect is pending or running.
     * [now] is a monotonic clock (elapsed realtime).
     */
    @Synchronized
    fun update(reconnecting: Boolean, now: Long): Decision {
        if (!reconnecting) {
            outageStart = null
            return release()
        }
        val start = outageStart ?: now.also { outageStart = it }
        val left = capMillis - (now - start)
        if (left <= 0) return release()
        if (held) return Decision.Keep
        held = true
        return Decision.Acquire(left)
    }

    private fun release(): Decision {
        if (!held) return Decision.Keep
        held = false
        return Decision.Release
    }

    companion object {
        const val DEFAULT_CAP_MILLIS = 60_000L
    }
}
