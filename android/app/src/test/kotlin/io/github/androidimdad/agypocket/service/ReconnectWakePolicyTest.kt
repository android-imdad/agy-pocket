package io.github.androidimdad.agypocket.service

import io.github.androidimdad.agypocket.service.ReconnectWakePolicy.Decision
import org.junit.Assert.assertEquals
import org.junit.Test

class ReconnectWakePolicyTest {
    @Test
    fun anOutageTakesTheLockWithTheWholeBudgetAndReleasesItOnReconnect() {
        val policy = ReconnectWakePolicy(capMillis = 60_000)
        assertEquals("all connected: nothing to do", Decision.Keep, policy.update(reconnecting = false, now = 0))
        assertEquals(Decision.Acquire(60_000), policy.update(reconnecting = true, now = 1_000))
        assertEquals("already held", Decision.Keep, policy.update(reconnecting = true, now = 5_000))
        assertEquals(Decision.Release, policy.update(reconnecting = false, now = 9_000))
        assertEquals(Decision.Keep, policy.update(reconnecting = false, now = 10_000))
    }

    @Test
    fun theCapCountsTheWholeOutageAndIsNotRenewedWithinIt() {
        val policy = ReconnectWakePolicy(capMillis = 60_000)
        assertEquals(Decision.Acquire(60_000), policy.update(true, now = 0))
        assertEquals(Decision.Release, policy.update(true, now = 60_000))
        // Still the same outage: rely on network callbacks and the next attempt.
        assertEquals(Decision.Keep, policy.update(true, now = 61_000))
        assertEquals(Decision.Keep, policy.update(true, now = 600_000))
        // Connected again, then a new outage gets a fresh budget.
        assertEquals(Decision.Keep, policy.update(false, now = 600_500))
        assertEquals(Decision.Acquire(60_000), policy.update(true, now = 700_000))
    }

    @Test
    fun aLockTakenLateInTheOutageOnlyGetsWhatIsLeft() {
        val policy = ReconnectWakePolicy(capMillis = 60_000)
        policy.update(true, now = 0)
        assertEquals(Decision.Release, policy.update(false, now = 10_000))
        assertEquals(Decision.Acquire(60_000), policy.update(true, now = 20_000))
        assertEquals(Decision.Keep, policy.update(true, now = 50_000))
        assertEquals(Decision.Release, policy.update(true, now = 80_001))
    }
}
