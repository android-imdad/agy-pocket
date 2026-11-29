package io.github.androidimdad.agypocket.service

/** What the connection service's persistent notification counts. */
data class ServiceCounts(val connected: Int, val paired: Int)

/**
 * Remembers the newest counts for the persistent notification of [ConnectionService].
 *
 * Every start command must call startForeground() again, and that call replaces the
 * notification. It has to post the counts the service already knows: posting zeros there
 * left "Not connected" in the shade while the phone was connected, because the counts flow
 * only emits on change and so never corrected it. Free of Android types so it runs on the
 * JVM in unit tests.
 */
class ServiceNotificationState {
    private var latest: ServiceCounts? = null

    /** The counts to post for a start command; null until the first counts arrive. */
    @Synchronized
    fun forStartCommand(): ServiceCounts? = latest

    /** Records [counts]. Returns true when they differ from what was last posted. */
    @Synchronized
    fun onCounts(counts: ServiceCounts): Boolean {
        if (counts == latest) return false
        latest = counts
        return true
    }
}
