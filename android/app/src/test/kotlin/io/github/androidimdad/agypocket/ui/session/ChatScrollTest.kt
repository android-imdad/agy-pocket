package io.github.androidimdad.agypocket.ui.session

import io.github.androidimdad.agypocket.ui.session.ChatScroll.Geometry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatScrollTest {
    private val threshold = 120 // 48 dp at 2.5x

    @Test
    fun anEmptyListIsAtTheBottom() {
        val g = Geometry(totalItems = 0, lastVisibleIndex = -1, lastVisibleEnd = 0, contentEnd = 1000)
        assertEquals(0, ChatScroll.distanceToBottom(g))
        assertTrue(ChatScroll.isNearBottom(g, threshold))
    }

    @Test
    fun theLastItemEndingAtTheViewportEndIsTheBottom() {
        val g = Geometry(totalItems = 5, lastVisibleIndex = 4, lastVisibleEnd = 1000, contentEnd = 1000)
        assertEquals(0, ChatScroll.distanceToBottom(g))
        // A short list that ends above the viewport's end is at the bottom too.
        assertEquals(0, ChatScroll.distanceToBottom(g.copy(lastVisibleEnd = 400)))
    }

    @Test
    fun withinTheThresholdStillFollows() {
        val g = Geometry(totalItems = 5, lastVisibleIndex = 4, lastVisibleEnd = 1100, contentEnd = 1000)
        assertEquals(100, ChatScroll.distanceToBottom(g))
        assertTrue(ChatScroll.isNearBottom(g, threshold))
        assertTrue(ChatScroll.isNearBottom(g.copy(lastVisibleEnd = 1000 + threshold), threshold))
        assertFalse(ChatScroll.isNearBottom(g.copy(lastVisibleEnd = 1001 + threshold), threshold))
    }

    @Test
    fun aLongLastItemWhoseEndIsOffScreenIsNotTheBottom() {
        // A streaming reply taller than the list: its top shows, its end does not.
        val g = Geometry(totalItems = 3, lastVisibleIndex = 2, lastVisibleEnd = 5000, contentEnd = 1000)
        assertEquals(4000, ChatScroll.distanceToBottom(g))
        assertFalse(ChatScroll.isNearBottom(g, threshold))
    }

    @Test
    fun scrolledUpSoTheLastItemIsHiddenIsNotTheBottom() {
        val g = Geometry(totalItems = 40, lastVisibleIndex = 30, lastVisibleEnd = 990, contentEnd = 1000)
        assertEquals(Int.MAX_VALUE, ChatScroll.distanceToBottom(g))
        assertFalse(ChatScroll.isNearBottom(g, threshold))
        // Before the first layout nothing is visible yet.
        assertFalse(ChatScroll.isNearBottom(Geometry(3, -1, 0, 1000), threshold))
    }
}
