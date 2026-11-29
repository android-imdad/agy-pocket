package io.github.androidimdad.agypocket.update

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UpdateManagerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val page = "https://github.com/android-imdad/agy-pocket/releases/tag/v0.2.0"
    private val v020 = Release(requireNotNull(SemVer.parse("0.2.0")), page)
    private var now = 1_800_000_000_000L
    private val results = ArrayDeque<UpdateResult>()
    private var checks = 0
    private val notified = mutableListOf<Release>()

    private val store by lazy { UpdateStore { tmp.root.resolve("updates.json") } }

    private fun manager(current: String = "0.1.0") = UpdateManager(
        store = store,
        current = requireNotNull(SemVer.parse(current)),
        notifier = { notified += it },
        clock = { now },
        check = {
            checks++
            results.removeFirst()
        },
    )

    @Test
    fun appStartChecksOncePerProcess() = runBlocking {
        val m = manager()
        results += UpdateResult.NoRelease
        m.onAppStart()
        m.onAppStart()
        assertEquals(1, checks)
    }

    @Test
    fun serviceChecksAtMostDaily() = runBlocking {
        val m = manager()
        results += listOf(UpdateResult.NoRelease, UpdateResult.Failed("offline"), UpdateResult.NoRelease)
        m.checkIfDue()
        m.checkIfDue()
        assertEquals("one check per day", 1, checks)
        now += UpdatePolicy.INTERVAL_MILLIS
        m.checkIfDue()
        assertEquals(2, checks)
        // A failure also waits a day.
        now += UpdatePolicy.INTERVAL_MILLIS - 1
        m.checkIfDue()
        assertEquals(2, checks)
        now += 1
        m.checkIfDue()
        assertEquals(3, checks)
    }

    @Test
    fun turnedOffMeansNoAutomaticChecks() = runBlocking {
        val m = manager()
        m.setAutoCheck(false)
        m.onAppStart()
        now += 10 * UpdatePolicy.INTERVAL_MILLIS
        m.checkIfDue()
        assertEquals(0, checks)
        assertEquals(false, m.state.first().autoCheck)
        // "Check now" still works.
        results += UpdateResult.NoRelease
        assertEquals(UpdateResult.NoRelease, m.checkNow())
        assertEquals(1, checks)
    }

    @Test
    fun newerReleaseShowsAndNotifiesOncePerVersion() = runBlocking {
        val m = manager()
        results += listOf(UpdateResult.Available(v020), UpdateResult.Available(v020))
        m.checkIfDue()
        assertEquals(v020, m.state.first().available)
        assertEquals(listOf(v020), notified)
        now += UpdatePolicy.INTERVAL_MILLIS
        m.checkIfDue()
        assertEquals("not again for the same version", listOf(v020), notified)
        // A failed check keeps the banner; an up-to-date one clears it.
        results += UpdateResult.Failed("offline")
        m.checkNow()
        assertEquals(v020, m.state.first().available)
        results += UpdateResult.UpToDate(v020.version)
        m.checkNow()
        assertNull(m.state.first().available)
    }

    @Test
    fun manualChecksDoNotNotify() = runBlocking {
        val m = manager()
        results += UpdateResult.Available(v020)
        assertTrue(m.checkNow() is UpdateResult.Available)
        assertEquals(emptyList<Release>(), notified)
        assertEquals(v020, m.state.first().available)
        // Nor does a later automatic check for the version the user already saw.
        results += UpdateResult.Available(v020)
        now += UpdatePolicy.INTERVAL_MILLIS
        m.checkIfDue()
        assertEquals(emptyList<Release>(), notified)
    }

    @Test
    fun noBannerOnceThisBuildCaughtUp() = runBlocking {
        results += UpdateResult.Available(v020)
        manager().checkNow()
        // The phone was updated to 0.2.0; the stored release is not newer any more.
        assertNull(manager(current = "0.2.0").state.first().available)
    }
}
