package io.github.androidimdad.agypocket.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServiceNotificationStateTest {
    @Test
    fun aStartCommandBeforeAnyCountsPostsNothingKnown() {
        assertNull(ServiceNotificationState().forStartCommand())
    }

    @Test
    fun aLaterStartCommandRepostsTheCurrentCountsNotZeros() {
        val state = ServiceNotificationState()
        assertTrue(state.onCounts(ServiceCounts(connected = 1, paired = 1)))
        // MainActivity starts the service again on every open.
        assertEquals(ServiceCounts(1, 1), state.forStartCommand())
        assertEquals(ServiceCounts(1, 1), state.forStartCommand())
    }

    @Test
    fun updatesAfterAStartCommandStillPost() {
        val state = ServiceNotificationState()
        state.onCounts(ServiceCounts(1, 2))
        state.forStartCommand()
        assertTrue("a real change posts", state.onCounts(ServiceCounts(2, 2)))
        assertFalse("the same counts again do not", state.onCounts(ServiceCounts(2, 2)))
        assertTrue(state.onCounts(ServiceCounts(0, 2)))
        assertEquals(ServiceCounts(0, 2), state.forStartCommand())
    }
}
