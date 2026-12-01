package io.github.androidimdad.agypocket.ui.macs

import io.github.androidimdad.agypocket.R
import io.github.androidimdad.agypocket.update.Release
import io.github.androidimdad.agypocket.update.SemVer
import io.github.androidimdad.agypocket.update.UpdateResult
import org.junit.Assert.assertEquals
import org.junit.Test

class UpdateReportTest {
    private fun v(s: String) = requireNotNull(SemVer.parse(s))

    private val page = "https://github.com/android-imdad/agy-pocket/releases/tag/v0.3.0"

    @Test
    fun theLatestReleaseIsThisBuild() {
        assertEquals(
            UpdateReport(R.string.update_is_latest, listOf("0.3.0-rc.2"), R.string.update_ok),
            updateReport(UpdateResult.UpToDate(v("0.3.0-rc.2")), v("0.3.0-rc.2")),
        )
    }

    @Test
    fun thisBuildIsNewerThanTheLatestRelease() {
        assertEquals(
            UpdateReport(R.string.update_ahead_of_latest, listOf("0.3.0-rc.2", "0.2.0"), R.string.update_ok),
            updateReport(UpdateResult.UpToDate(v("0.2.0")), v("0.3.0-rc.2")),
        )
    }

    @Test
    fun aNewerReleaseOpensItsPage() {
        assertEquals(
            UpdateReport(R.string.update_banner, listOf("0.3.0", "0.3.0-rc.2"), R.string.update_banner_action, page),
            updateReport(UpdateResult.Available(Release(v("0.3.0"), page)), v("0.3.0-rc.2")),
        )
    }

    @Test
    fun noReleaseAndFailuresOnlyHaveOk() {
        assertEquals(
            UpdateReport(R.string.update_no_release, emptyList(), R.string.update_ok),
            updateReport(UpdateResult.NoRelease, v("0.3.0")),
        )
        assertEquals(
            UpdateReport(R.string.update_failed, emptyList(), R.string.update_ok),
            updateReport(UpdateResult.Failed("timed out"), v("0.3.0")),
        )
    }
}
