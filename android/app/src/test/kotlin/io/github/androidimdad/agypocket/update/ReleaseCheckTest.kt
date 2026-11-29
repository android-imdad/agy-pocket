package io.github.androidimdad.agypocket.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReleaseCheckTest {
    private val page = "https://github.com/android-imdad/agy-pocket/releases/tag/v0.2.0"

    private fun v(s: String) = requireNotNull(SemVer.parse(s))

    private fun json(tag: String, url: String = page, draft: Boolean = false, prerelease: Boolean = false) =
        """{"url":"https://api.github.com/repos/android-imdad/agy-pocket/releases/1","html_url":"$url",""" +
            """"id":1,"tag_name":"$tag","name":"agy-pocket","draft":$draft,"prerelease":$prerelease,""" +
            """"assets":[],"body":"notes"}"""

    @Test
    fun newerReleaseIsAvailable() {
        assertEquals(
            UpdateResult.Available(Release(v("0.2.0"), page)),
            ReleaseCheck.evaluate(v("0.1.0"), 200, json("v0.2.0")),
        )
        // A release candidate build is older than its release.
        assertTrue(ReleaseCheck.evaluate(v("0.2.0-rc.1"), 200, json("v0.2.0")) is UpdateResult.Available)
    }

    @Test
    fun sameOrOlderIsUpToDate() {
        for (tag in listOf("v0.2.0", "v0.1.9", "0.2.0-rc.1")) {
            assertEquals(tag, UpdateResult.UpToDate(v(tag)), ReleaseCheck.evaluate(v("0.2.0"), 200, json(tag)))
        }
    }

    @Test
    fun draftsPrereleasesAnd404AreNoRelease() {
        val current = v("0.1.0")
        assertEquals(UpdateResult.NoRelease, ReleaseCheck.evaluate(current, 200, json("v9.0.0", draft = true)))
        assertEquals(UpdateResult.NoRelease, ReleaseCheck.evaluate(current, 200, json("v9.0.0-rc.1", prerelease = true)))
        assertEquals(UpdateResult.NoRelease, ReleaseCheck.evaluate(current, 404, """{"message":"Not Found"}"""))
    }

    @Test
    fun badRepliesFail() {
        val current = v("0.1.0")
        for ((status, body) in listOf(
            200 to "not json",
            200 to """{"tag_name":"v1.0.0"}""",
            200 to json("latest"),
            200 to null,
            403 to """{"message":"API rate limit exceeded"}""",
            500 to "",
            301 to "",
        )) {
            assertTrue("$status $body", ReleaseCheck.evaluate(current, status, body) is UpdateResult.Failed)
        }
    }

    @Test
    fun onlyAgyPocketReleasePagesAreAccepted() {
        assertTrue(ReleaseCheck.isReleasePage(page))
        for (bad in listOf(
            "http://github.com/android-imdad/agy-pocket/releases/tag/v0.2.0",
            "https://github.com/android-imdad/agy-pocket/releases/",
            "https://github.com/someone-else/agy-pocket/releases/tag/v0.2.0",
            "https://github.com.evil.example/android-imdad/agy-pocket/releases/x",
            "https://github.com/android-imdad/agy-pocket/releases/tag/v0.2.0 x",
            "intent://github.com/android-imdad/agy-pocket/releases/#Intent;end",
            "javascript:alert(1)",
            ReleaseCheck.RELEASES_PAGE_PREFIX + "a".repeat(600),
        )) {
            assertFalse(bad, ReleaseCheck.isReleasePage(bad))
            assertTrue(bad, ReleaseCheck.evaluate(v("0.1.0"), 200, json("v0.2.0", url = bad)) is UpdateResult.Failed)
        }
    }

    @Test
    fun urlAndHeaders() {
        assertEquals("https://api.github.com/repos/android-imdad/agy-pocket/releases/latest", ReleaseCheck.LATEST_URL)
        assertEquals("agy-pocket/0.1.0", ReleaseCheck.userAgent("0.1.0"))
        assertEquals("application/vnd.github+json", ReleaseCheck.ACCEPT)
    }

    @Test
    fun policyChecksAtMostDaily() {
        val day = UpdatePolicy.INTERVAL_MILLIS
        val t = 1_800_000_000_000L
        assertTrue("first check", UpdatePolicy.isDue(t, 0, autoCheck = true))
        assertFalse(UpdatePolicy.isDue(t + day - 1, t, autoCheck = true))
        assertTrue(UpdatePolicy.isDue(t + day, t, autoCheck = true))
        assertFalse("off", UpdatePolicy.isDue(t + 10 * day, t, autoCheck = false))
        assertTrue("clock set back", UpdatePolicy.isDue(t - 1, t, autoCheck = true))
        assertEquals(UpdatePolicy.MAX_WAIT_MILLIS, UpdatePolicy.waitMillis(t, t, autoCheck = true))
        assertEquals(5, UpdatePolicy.waitMillis(t + day - 5, t, autoCheck = true))
        assertEquals(0, UpdatePolicy.waitMillis(t + day, t, autoCheck = true))
        assertEquals(UpdatePolicy.MAX_WAIT_MILLIS, UpdatePolicy.waitMillis(t + day, t, autoCheck = false))
    }
}
