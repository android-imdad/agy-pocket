package io.github.androidimdad.agypocket.hub

/**
 * The decisions behind session notifications, kept free of Android types so they run
 * on the JVM in unit tests.
 *
 * - Each session has at most one alerting notification: new session, needs input and
 *   finished all use the same tag and id, so a later alert replaces the earlier one
 *   (each still goes to its own channel, keeping that channel's importance).
 * - All alerts of one Mac share an explicit group with an app-built summary, so Android
 *   never auto-groups them into a bundle whose tap only opens the launcher.
 * - Every PendingIntent is distinct per target (request code and data URI).
 */
enum class SessionAlert(val rank: Int) {
    NEW_SESSION(0),
    FINISHED(1),
    NEEDS_INPUT(2),
}

/** Where a tap on a notification should lead. */
sealed interface AlertTarget {
    data class Session(val macId: String, val sessionId: String) : AlertTarget

    data class MacSessions(val macId: String) : AlertTarget
}

/** One session alert currently on screen. */
data class ShowingAlert(val sessionId: String, val kind: SessionAlert, val line: String)

/** What the group summary of one Mac should look like. */
sealed interface SummaryPlan {
    data object Remove : SummaryPlan

    /** [top] is the most urgent showing alert; the summary uses its channel. */
    data class Show(val target: AlertTarget, val lines: List<String>, val top: SessionAlert) : SummaryPlan
}

object AlertKeys {
    /** The service's persistent notification. */
    const val SERVICE_ID = 1

    /** Every session alert uses this id; the tag tells sessions apart. */
    const val SESSION_ALERT_ID = 10

    /** The per-Mac group summary uses this id with [summaryTag]. */
    const val SUMMARY_ID = 20

    /** The "Updates" notification for a newer agy-pocket release. */
    const val UPDATE_ID = 30

    fun sessionTag(macId: String, sessionId: String): String = "$macId/$sessionId"

    fun summaryTag(macId: String): String = "summary/$macId"

    fun groupKey(macId: String): String = "io.github.androidimdad.agypocket.mac.$macId"

    /** The session id if [tag] is a session alert tag of [macId]. */
    fun sessionIdOf(tag: String?, macId: String): String? {
        val prefix = "$macId/"
        if (tag == null || !tag.startsWith(prefix)) return null
        return tag.removePrefix(prefix).takeIf { it.isNotEmpty() && '/' !in it }
    }

    /** Request code for a tap target: stable, and never the service's 0. */
    fun requestCode(target: AlertTarget): Int {
        val key = when (target) {
            is AlertTarget.Session -> "session/${target.macId}/${target.sessionId}"
            is AlertTarget.MacSessions -> "mac/${target.macId}"
        }
        return (key.hashCode() and 0x3fffffff) or 0x40000000
    }

    /** Data URI that also keeps PendingIntents for different targets apart. */
    fun dataUri(target: AlertTarget): String = when (target) {
        is AlertTarget.Session -> "agypocket-app://session/${enc(target.macId)}/${enc(target.sessionId)}"
        is AlertTarget.MacSessions -> "agypocket-app://mac/${enc(target.macId)}"
    }

    private fun enc(s: String): String = java.net.URLEncoder.encode(s, "UTF-8")
}

object AlertPlanner {
    /** The summary for one Mac, given its showing session alerts (any order). */
    fun summary(macId: String, showing: List<ShowingAlert>): SummaryPlan {
        if (showing.isEmpty()) return SummaryPlan.Remove
        val ordered = showing.sortedWith(compareByDescending<ShowingAlert> { it.kind.rank }.thenBy { it.sessionId })
        val target = if (showing.size == 1) {
            AlertTarget.Session(macId, showing.single().sessionId)
        } else {
            AlertTarget.MacSessions(macId)
        }
        return SummaryPlan.Show(target, ordered.map { it.line }, ordered.first().kind)
    }

    /**
     * Whether a resolved card should remove the session's alert: only while that alert is
     * still the "needs input" one, never a newer "finished" or "new session" alert.
     */
    fun removeOnCardResolved(current: SessionAlert?): Boolean = current == SessionAlert.NEEDS_INPUT

    /**
     * Whether an ended session should remove its alert: always, whatever its kind. A
     * "finished" or "new session" alert for a session that no longer runs only misleads,
     * in the shade and on the lock screen.
     */
    fun removeOnSessionEnded(current: SessionAlert?): Boolean = current != null
}

/**
 * The session alerts this app has on screen, per Mac. Kept in memory because
 * NotificationManager's list of active notifications lags behind `notify()`;
 * [reconcile] drops alerts the user has since tapped or swiped away.
 */
class AlertBook {
    private val byMac = HashMap<String, LinkedHashMap<String, ShowingAlert>>()

    @Synchronized
    fun posted(macId: String, alert: ShowingAlert): SummaryPlan {
        byMac.getOrPut(macId) { LinkedHashMap() }[alert.sessionId] = alert
        return summary(macId)
    }

    @Synchronized
    fun kindOf(macId: String, sessionId: String): SessionAlert? = byMac[macId]?.get(sessionId)?.kind

    @Synchronized
    fun removed(macId: String, sessionId: String): SummaryPlan {
        byMac[macId]?.remove(sessionId)
        return summary(macId)
    }

    /**
     * The session ended: forgets its alert of any kind. Returns the new summary, or null when
     * the book had no alert for it (nothing to change).
     */
    @Synchronized
    fun sessionEnded(macId: String, sessionId: String): SummaryPlan? {
        val alerts = byMac[macId] ?: return null
        if (!AlertPlanner.removeOnSessionEnded(alerts[sessionId]?.kind)) return null
        alerts.remove(sessionId)
        return summary(macId)
    }

    /** Removes the alerts [drop] selects; returns their session ids and the new summary. */
    @Synchronized
    fun removeWhere(macId: String, drop: (ShowingAlert) -> Boolean): Pair<List<String>, SummaryPlan> {
        val alerts = byMac[macId] ?: return emptyList<String>() to SummaryPlan.Remove
        val gone = alerts.values.filter(drop).map { it.sessionId }
        gone.forEach { alerts.remove(it) }
        return gone to summary(macId)
    }

    /** Keeps only alerts whose session is still among [onScreen]. */
    @Synchronized
    fun reconcile(macId: String, onScreen: Set<String>): SummaryPlan {
        byMac[macId]?.keys?.retainAll(onScreen)
        return summary(macId)
    }

    @Synchronized
    fun clear(macId: String) {
        byMac.remove(macId)
    }

    @Synchronized
    fun summary(macId: String): SummaryPlan = AlertPlanner.summary(macId, byMac[macId]?.values?.toList().orEmpty())
}
