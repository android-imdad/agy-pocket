package io.github.androidimdad.agypocket.update

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * The phone's update check: one HTTPS GET with a `User-Agent: agy-pocket/<version>` and an
 * `Accept` header, and no cookies, credentials or identifiers. A release build asks for
 * [ReleaseCheck.LATEST_URL]; a pre-release build asks for [ReleaseCheck.LIST_URL], whose
 * `per_page=10` is the only query string ([ReleaseCheck.asksForList]).
 *
 * It uses its own [OkHttpClient] ([newClient]), with the system trust store: never the
 * pinned client that talks to Macs. Tests pass a local server's URLs.
 */
class UpdateChecker(
    private val client: OkHttpClient,
    private val current: SemVer,
    private val latestUrl: HttpUrl = ReleaseCheck.LATEST_URL.toHttpUrl(),
    private val listUrl: HttpUrl = ReleaseCheck.LIST_URL.toHttpUrl(),
) {
    suspend fun check(): UpdateResult = withContext(Dispatchers.IO) {
        val list = ReleaseCheck.asksForList(current)
        val evaluate: (Int, String?) -> UpdateResult = if (list) {
            { status, body -> ReleaseCheck.evaluateList(current, status, body) }
        } else {
            { status, body -> ReleaseCheck.evaluate(current, status, body) }
        }
        val request = Request.Builder()
            .url(if (list) listUrl else latestUrl)
            .header("User-Agent", ReleaseCheck.userAgent(current.toString()))
            .header("Accept", ReleaseCheck.ACCEPT)
            .get()
            .build()
        try {
            client.newCall(request).execute().use { response ->
                if (response.code != 200) return@use evaluate(response.code, null)
                val source = response.body?.source()
                    ?: return@use UpdateResult.Failed("empty reply from GitHub")
                if (source.request(ReleaseCheck.MAX_REPLY_BYTES + 1)) {
                    return@use UpdateResult.Failed("the reply from GitHub is too large")
                }
                evaluate(200, source.buffer.readUtf8())
            }
        } catch (e: IOException) {
            UpdateResult.Failed(e.message ?: "network error")
        }
    }

    companion object {
        /**
         * A client for the update check only: the platform's trust store (no pinning), no
         * cookies, no cache, and no redirects, so the request never goes to another host.
         */
        fun newClient(): OkHttpClient = OkHttpClient.Builder()
            .cookieJar(CookieJar.NO_COOKIES)
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()
    }
}
