package io.github.androidimdad.agypocket.update

import kotlinx.coroutines.runBlocking
import okhttp3.CookieJar
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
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

    private fun checker(current: String = "0.1.0") =
        UpdateChecker(client, requireNotNull(SemVer.parse(current)), server.url(path))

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
        assertEquals("agy-pocket/0.1.0", second.getHeader("User-Agent"))
        assertEquals("application/vnd.github+json", second.getHeader("Accept"))
        assertNull("no cookies, even after Set-Cookie", second.getHeader("Cookie"))
        assertNull(second.getHeader("Authorization"))
        val names = second.headers.names().map { it.lowercase() }.toSet()
        // OkHttp's own transport headers, and ours.
        assertEquals(setOf("host", "connection", "accept-encoding", "user-agent", "accept"), names)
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
