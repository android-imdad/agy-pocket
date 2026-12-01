package io.github.androidimdad.agypocket.update

import kotlinx.coroutines.runBlocking
import okhttp3.CookieJar
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class UpdateCheckerTest {
    private lateinit var server: MockWebServer
    private val client = UpdateChecker.newClient()
    private val path = "/repos/android-imdad/agy-pocket/releases/latest"
    private val listPath = "/repos/android-imdad/agy-pocket/releases?per_page=10"
    private val release =
        """{"tag_name":"v0.2.0","html_url":"https://github.com/android-imdad/agy-pocket/releases/tag/v0.2.0",""" +
            """"draft":false,"prerelease":false}"""

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
    }

    @After
    fun tearDown() {
        server.shutdown()
        client.dispatcher.executorService.shutdown()
    }

    /** A pre-release's list: 0.3.0-rc.2 is the newest. */
    private val releases =
        """[{"tag_name":"v0.3.0-rc.2","html_url":"https://github.com/android-imdad/agy-pocket/releases/tag/v0.3.0-rc.2",""" +
            """"draft":false,"prerelease":true},""" +
            """{"tag_name":"v0.3.0-rc.1","html_url":"https://github.com/android-imdad/agy-pocket/releases/tag/v0.3.0-rc.1",""" +
            """"draft":false,"prerelease":true},""" +
            """{"tag_name":"v0.2.0","html_url":"https://github.com/android-imdad/agy-pocket/releases/tag/v0.2.0",""" +
            """"draft":false,"prerelease":false}]"""

    private fun checker(current: String = "0.1.0") =
        UpdateChecker(client, requireNotNull(SemVer.parse(current)), server.url(path), server.url(listPath))

    @Test
    fun sendsOnlyTheVersionAndAcceptHeaders() = runBlocking {
        server.enqueue(MockResponse().setBody(release).addHeader("Set-Cookie", "a=b"))
        server.enqueue(MockResponse().setBody(release))
        val first = checker().check()
        assertTrue("$first", first is UpdateResult.Available)
        checker().check()
        server.takeRequest(5, TimeUnit.SECONDS)
        val second = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("GET", second.method)
        assertEquals(path, second.path)
        assertNull("no query", second.requestUrl?.query)
        assertOnlyOurHeaders(second, "agy-pocket/0.1.0")
    }

    private fun assertOnlyOurHeaders(request: RecordedRequest, userAgent: String) {
        assertEquals(userAgent, request.getHeader("User-Agent"))
        assertEquals("application/vnd.github+json", request.getHeader("Accept"))
        assertNull("no cookies, even after Set-Cookie", request.getHeader("Cookie"))
        assertNull(request.getHeader("Authorization"))
        val names = request.headers.names().map { it.lowercase() }.toSet()
        // OkHttp's own transport headers, and ours.
        assertEquals(setOf("host", "connection", "accept-encoding", "user-agent", "accept"), names)
    }

    @Test
    fun aPreReleaseBuildAsksForTheReleaseList() = runBlocking {
        server.enqueue(MockResponse().setBody(releases).addHeader("Set-Cookie", "a=b"))
        server.enqueue(MockResponse().setBody(releases))
        val rc2 = SemVer(0, 3, 0, listOf("rc", "2"))
        assertEquals(
            UpdateResult.Available(Release(rc2, "https://github.com/android-imdad/agy-pocket/releases/tag/v0.3.0-rc.2")),
            checker("0.3.0-rc.1").check(),
        )
        assertEquals(UpdateResult.UpToDate(rc2), checker("0.3.0-rc.2").check())
        server.takeRequest(5, TimeUnit.SECONDS)
        val second = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("GET", second.method)
        assertEquals(listPath, second.path)
        assertEquals("per_page=10", second.requestUrl?.query)
        assertOnlyOurHeaders(second, "agy-pocket/0.3.0-rc.2")
    }

    @Test
    fun aReleaseBuildAsksForTheLatestRelease() = runBlocking {
        server.enqueue(MockResponse().setBody(release))
        assertEquals(UpdateResult.UpToDate(SemVer(0, 2, 0)), checker("0.3.0").check())
        val request = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals(path, request.path)
        assertNull("no query", request.requestUrl?.query)
        // The list is not a releases/latest reply.
        server.enqueue(MockResponse().setBody(releases))
        assertTrue(checker("0.1.0").check() is UpdateResult.Failed)
        assertEquals(path, server.takeRequest(5, TimeUnit.SECONDS)!!.path)
    }

    @Test
    fun theListRequestNotFoundAndErrors() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"message":"Not Found"}"""))
        assertEquals(UpdateResult.NoRelease, checker("0.3.0-rc.1").check())
        assertEquals(listPath, server.takeRequest(5, TimeUnit.SECONDS)!!.path)
        server.enqueue(MockResponse().setBody("[]"))
        assertEquals(UpdateResult.NoRelease, checker("0.3.0-rc.1").check())
        server.enqueue(MockResponse().setResponseCode(403).setBody("{}"))
        assertEquals(UpdateResult.Failed("GitHub answered HTTP 403"), checker("0.3.0-rc.1").check())
        server.enqueue(MockResponse().setBody(release))
        assertEquals(UpdateResult.Failed("unexpected reply from GitHub"), checker("0.3.0-rc.1").check())
        val big = "x".repeat((ReleaseCheck.MAX_REPLY_BYTES + 10).toInt())
        server.enqueue(MockResponse().setBody(big))
        assertEquals(UpdateResult.Failed("the reply from GitHub is too large"), checker("0.3.0-rc.1").check())
    }

    @Test
    fun notFoundAndErrors() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"message":"Not Found"}"""))
        assertEquals(UpdateResult.NoRelease, checker().check())
        server.enqueue(MockResponse().setResponseCode(403).setBody("{}"))
        assertEquals(UpdateResult.Failed("GitHub answered HTTP 403"), checker().check())
        server.enqueue(MockResponse().setBody(release))
        assertTrue(checker("0.2.0").check() is UpdateResult.UpToDate)
    }

    @Test
    fun redirectsAreNotFollowed() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", server.url("/elsewhere")))
        server.enqueue(MockResponse().setBody(release))
        assertEquals(UpdateResult.Failed("GitHub answered HTTP 302"), checker().check())
        assertEquals(1, server.requestCount)
    }

    @Test
    fun tooLargeRepliesFail() = runBlocking {
        val big = "x".repeat((ReleaseCheck.MAX_REPLY_BYTES + 10).toInt())
        server.enqueue(MockResponse().setBody(big))
        assertEquals(UpdateResult.Failed("the reply from GitHub is too large"), checker().check())
    }

    @Test
    fun networkErrorsFail() = runBlocking {
        server.shutdown()
        assertTrue(checker().check() is UpdateResult.Failed)
    }

    @Test
    fun theClientIsItsOwn() {
        assertFalse(client.followRedirects)
        assertFalse(client.followSslRedirects)
        assertEquals(CookieJar.NO_COOKIES, client.cookieJar)
        assertNull(client.cache)
        // No pinning: the system trust store decides.
        assertTrue(client.certificatePinner.pins.isEmpty())
    }
}
