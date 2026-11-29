package io.github.androidimdad.agypocket.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EventCursorTest {
    @Test
    fun dropsSeqsAlreadySeenInTheEpoch() {
        val cursor = EventCursor("e1", 41)
        assertFalse(cursor.onWelcome("e1", 57))
        assertFalse(cursor.accept(40))
        assertFalse(cursor.accept(41))
        assertTrue(cursor.accept(42))
        assertFalse(cursor.accept(42))
        assertTrue(cursor.accept(45)) // gaps are fine (the daemon drops the oldest when full)
        assertFalse(cursor.accept(43))
        assertEquals(45, cursor.ack)
    }

    @Test
    fun newEpochResetsAck() {
        val cursor = EventCursor("old", 41)
        assertTrue(cursor.onWelcome("new", 3))
        assertEquals("new", cursor.epoch)
        assertEquals(0, cursor.ack)
        assertTrue(cursor.accept(1))
        assertTrue(cursor.accept(2))
    }

    @Test
    fun firstWelcomeCountsAsAnEpochChange() {
        val cursor = EventCursor(null, 0)
        assertNull(cursor.epoch)
        assertTrue(cursor.onWelcome("e1", 0))
        assertEquals("e1", cursor.epoch)
    }

    @Test
    fun ackAboveLastSeqInTheSameEpochIsClamped() {
        val cursor = EventCursor("e1", 90)
        assertFalse(cursor.onWelcome("e1", 57))
        assertEquals(57, cursor.ack)
        assertTrue(cursor.accept(58))
    }

    @Test
    fun negativeAckIsTreatedAsZero() {
        assertEquals(0, EventCursor("e1", -5).ack)
    }
}
