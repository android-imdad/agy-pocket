package io.github.androidimdad.agypocket.update

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean

/** Posts the low-importance "Updates" notification. */
fun interface UpdateNotifier {
    fun updateAvailable(release: Release)
}

/** What the Macs screen shows: the menu toggle and the banner. */
data class UpdateState(val autoCheck: Boolean, val available: Release?)

/**
 * The phone's update check: once when the app starts, at most once per
 * [UpdatePolicy.INTERVAL_MILLIS] while the connection service runs, and on demand.
 * Automatic checks are silent except for a newer release, which gets one notification
 * per version. Nothing is downloaded or installed; the banner and the notification open
 * the release page.
 */
class UpdateManager(
    private val store: UpdateStore,
    private val current: SemVer,
    private val notifier: UpdateNotifier,
    private val clock: () -> Long = System::currentTimeMillis,
    private val check: suspend () -> UpdateResult,
) {
    private val mutex = Mutex()
    private val startChecked = AtomicBoolean(false)

    val state: Flow<UpdateState> = store.prefs.map { UpdateState(it.autoCheck, available(it)) }

    /** The stored newer release, unless this build has caught up with it. */
    private fun available(prefs: UpdatePrefs): Release? {
        val version = prefs.availableVersion?.let(SemVer::parse) ?: return null
        val url = prefs.availableUrl?.takeIf(ReleaseCheck::isReleasePage) ?: return null
        return Release(version, url).takeIf { version > current }
    }

    suspend fun setAutoCheck(enabled: Boolean) {
        store.update { it.copy(autoCheck = enabled) }
    }

    /** The app started: check once per process, if automatic checks are on. */
    suspend fun onAppStart() {
        if (!startChecked.compareAndSet(false, true)) return
        mutex.withLock {
            if (store.snapshot().autoCheck) run(manual = false)
        }
    }

    /** The connection service's check, if one is due. */
    suspend fun checkIfDue() {
        mutex.withLock {
            val prefs = store.snapshot()
            if (UpdatePolicy.isDue(clock(), prefs.lastCheckAt, prefs.autoCheck)) run(manual = false)
        }
    }

    /** "Check now" in the Macs screen's menu. */
    suspend fun checkNow(): UpdateResult = mutex.withLock { run(manual = true) }

    /** Runs while the connection service runs. */
    suspend fun runWhileServiceRuns() {
        while (true) {
            checkIfDue()
            val prefs = store.snapshot()
            delay(UpdatePolicy.waitMillis(clock(), prefs.lastCheckAt, prefs.autoCheck).coerceAtLeast(1_000))
        }
    }

    private suspend fun run(manual: Boolean): UpdateResult {
        val result = check()
        val now = clock()
        store.update { prefs ->
            when (result) {
                is UpdateResult.Available -> prefs.copy(
                    lastCheckAt = now,
                    availableVersion = result.release.version.toString(),
                    availableUrl = result.release.url,
                )
                is UpdateResult.UpToDate, UpdateResult.NoRelease ->
                    prefs.copy(lastCheckAt = now, availableVersion = null, availableUrl = null)
                // Keep what an earlier check found.
                is UpdateResult.Failed -> prefs.copy(lastCheckAt = now)
            }
        }
        if (result is UpdateResult.Available) {
            val version = result.release.version.toString()
            if (store.snapshot().notifiedVersion != version) {
                // A manual check shows its result on screen; only automatic ones notify.
                if (!manual) notifier.updateAvailable(result.release)
                store.update { it.copy(notifiedVersion = version) }
            }
        }
        return result
    }
}
