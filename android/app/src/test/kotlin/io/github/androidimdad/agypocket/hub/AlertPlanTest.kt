package io.github.androidimdad.agypocket.hub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AlertPlanTest {
    private val mac = "m_7Hc2Wq9ZsK4bNy0T"
    private val other = "m_OtherMac0000000"

    @Test
    fun everyKindOfAlertForASessionSharesOneTagAndId() {
        // One id for all kinds, so new session -> needs input -> finished replace each other.
        val tag = AlertKeys.sessionTag(mac, "s1")
        assertEquals("$mac/s1", tag)
        assertEquals(AlertKeys.SESSION_ALERT_ID, 10)
        assertNotEquals(tag, AlertKeys.sessionTag(mac, "s2"))
        assertNotEquals(AlertKeys.SESSION_ALERT_ID, AlertKeys.SUMMARY_ID)
        assertNotEquals(AlertKeys.SESSION_ALERT_ID, AlertKeys.SERVICE_ID)
    }

    @Test
    fun groupsAndSummariesArePerMac() {
        assertNotEquals(AlertKeys.groupKey(mac), AlertKeys.groupKey(other))
        assertNotEquals(AlertKeys.summaryTag(mac), AlertKeys.summaryTag(other))
        // The summary tag is never mistaken for a session alert.
        assertNull(AlertKeys.sessionIdOf(AlertKeys.summaryTag(mac), mac))
    }

    @Test
    fun sessionIdOfParsesOnlyThisMacsSessionTags() {
        assertEquals("s1", AlertKeys.sessionIdOf("$mac/s1", mac))
        assertNull(AlertKeys.sessionIdOf("$other/s1", mac))
        assertNull(AlertKeys.sessionIdOf("$mac/", mac))
        assertNull(AlertKeys.sessionIdOf(null, mac))
    }

    @Test
    fun everyTapTargetGetsItsOwnRequestCodeAndUri() {
        val targets = listOf(
            AlertTarget.Session(mac, "s1"),
            AlertTarget.Session(mac, "s2"),
            AlertTarget.Session(other, "s1"),
            AlertTarget.MacSessions(mac),
            AlertTarget.MacSessions(other),
        )
        val codes = targets.map { AlertKeys.requestCode(it) }
        assertEquals("request codes are distinct", codes.size, codes.toSet().size)
        assertTrue("never 0, which the service notification uses", codes.all { it != 0 })
        assertEquals("stable", codes, targets.map { AlertKeys.requestCode(it) })
        val uris = targets.map { AlertKeys.dataUri(it) }
        assertEquals(uris.size, uris.toSet().size)
        assertEquals("agypocket-app://session/$mac/s1", uris[0])
        assertEquals("agypocket-app://mac/$mac", uris[3])
    }

    @Test
    fun summaryOpensTheSessionWhenOnlyOneIsAlerting() {
        assertEquals(SummaryPlan.Remove, AlertPlanner.summary(mac, emptyList()))
        val one = AlertPlanner.summary(mac, listOf(ShowingAlert("s1", SessionAlert.NEW_SESSION, "New session: shop")))
        assertEquals(
            SummaryPlan.Show(AlertTarget.Session(mac, "s1"), listOf("New session: shop"), SessionAlert.NEW_SESSION),
            one,
        )
        val two = AlertPlanner.summary(
            mac,
            listOf(
                ShowingAlert("s1", SessionAlert.FINISHED, "shop finished"),
                ShowingAlert("s2", SessionAlert.NEEDS_INPUT, "blog: Command"),
            ),
        ) as SummaryPlan.Show
        assertEquals(AlertTarget.MacSessions(mac), two.target)
        assertEquals("most urgent first", listOf("blog: Command", "shop finished"), two.lines)
        assertEquals(SessionAlert.NEEDS_INPUT, two.top)
    }

    @Test
    fun aResolvedCardOnlyRemovesANeedsInputAlert() {
        assertTrue(AlertPlanner.removeOnCardResolved(SessionAlert.NEEDS_INPUT))
        assertFalse(AlertPlanner.removeOnCardResolved(SessionAlert.FINISHED))
        assertFalse(AlertPlanner.removeOnCardResolved(SessionAlert.NEW_SESSION))
        assertFalse(AlertPlanner.removeOnCardResolved(null))
    }

    @Test
    fun theUsualSequenceKeepsOneAlertPerSession() {
        val book = AlertBook()
        // New session, then its trust card: one alert, the card replaces the new-session one.
        book.posted(mac, ShowingAlert("s1", SessionAlert.NEW_SESSION, "New session: shop"))
        val plan = book.posted(mac, ShowingAlert("s1", SessionAlert.NEEDS_INPUT, "shop: Workspace trust"))
        assertEquals(
            SummaryPlan.Show(AlertTarget.Session(mac, "s1"), listOf("shop: Workspace trust"), SessionAlert.NEEDS_INPUT),
            plan,
        )
        assertEquals(SessionAlert.NEEDS_INPUT, book.kindOf(mac, "s1"))

        // A second session: the summary now opens the Mac's sessions.
        val two = book.posted(mac, ShowingAlert("s2", SessionAlert.NEW_SESSION, "New session: blog")) as SummaryPlan.Show
        assertEquals(AlertTarget.MacSessions(mac), two.target)

        // Answered, then finished: the finished alert replaces it.
        book.posted(mac, ShowingAlert("s1", SessionAlert.FINISHED, "shop finished"))
        assertFalse(AlertPlanner.removeOnCardResolved(book.kindOf(mac, "s1")))

        // The user tapped s2's alert (auto-cancel): reconcile drops it.
        val after = book.reconcile(mac, setOf("s1")) as SummaryPlan.Show
        assertEquals(AlertTarget.Session(mac, "s1"), after.target)

        // Other Macs are separate.
        assertEquals(SummaryPlan.Remove, book.summary(other))
        assertEquals(SummaryPlan.Remove, book.removed(mac, "s1"))
    }

    @Test
    fun retainDropsStaleNeedsInputAlertsOnly() {
        val book = AlertBook()
        book.posted(mac, ShowingAlert("s1", SessionAlert.NEEDS_INPUT, "a: Command"))
        book.posted(mac, ShowingAlert("s2", SessionAlert.NEEDS_INPUT, "b: Question"))
        book.posted(mac, ShowingAlert("s3", SessionAlert.FINISHED, "c finished"))
        val (gone, plan) = book.removeWhere(mac) { it.kind == SessionAlert.NEEDS_INPUT && it.sessionId !in setOf("s2") }
        assertEquals(listOf("s1"), gone)
        assertEquals(listOf("b: Question", "c finished"), (plan as SummaryPlan.Show).lines)
        book.clear(mac)
        assertEquals(SummaryPlan.Remove, book.summary(mac))
    }

    @Test
    fun anEndedSessionRemovesItsAlertOfAnyKind() {
        // A "finished" alert outlives a card resolution, but not the end of its session.
        assertTrue(AlertPlanner.removeOnSessionEnded(SessionAlert.FINISHED))
        assertTrue(AlertPlanner.removeOnSessionEnded(SessionAlert.NEW_SESSION))
        assertTrue(AlertPlanner.removeOnSessionEnded(SessionAlert.NEEDS_INPUT))
        assertFalse(AlertPlanner.removeOnSessionEnded(null))

        val book = AlertBook()
        book.posted(mac, ShowingAlert("s1", SessionAlert.FINISHED, "agy-pocket-test finished"))
        book.posted(mac, ShowingAlert("s2", SessionAlert.NEEDS_INPUT, "blog: Command"))
        book.posted(other, ShowingAlert("s1", SessionAlert.FINISHED, "other finished"))

        // s1 ends (/exit): its finished alert goes and the summary now opens s2.
        val plan = book.sessionEnded(mac, "s1") as SummaryPlan.Show
        assertEquals(AlertTarget.Session(mac, "s2"), plan.target)
        assertEquals(listOf("blog: Command"), plan.lines)
        assertNull(book.kindOf(mac, "s1"))
        assertEquals("another Mac's session with the same id stays", SessionAlert.FINISHED, book.kindOf(other, "s1"))

        // Nothing to do for a session without an alert.
        assertNull(book.sessionEnded(mac, "s1"))
        assertNull(book.sessionEnded("m_unknown", "s1"))

        // The last alert of the Mac ending removes the summary.
        assertEquals(SummaryPlan.Remove, book.sessionEnded(mac, "s2"))
    }
}
