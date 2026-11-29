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
 * The phone's update check: one HTTPS GET of [ReleaseCheck.LATEST_URL] with a
 * `User-Agent: agy-pocket/<version>` and an `Accept` header, and no cookies, credentials,
 * query string or identifiers.
 *
 * It uses its own [OkHttpClient] ([newClient]), with the system trust store: never the
 * pinned client that talks to Macs.
 */
class UpdateChecker(
    private val client: OkHttpClient,
    private val current: SemVer,
    private val url: HttpUrl = ReleaseCheck.LATEST_URL.toHttpUrl(),
) {
    suspend fun check(): UpdateResult = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", ReleaseCheck.userAgent(current.toString()))
            .header("Accept", ReleaseCheck.ACCEPT)
            .get()
            .build()
        try {
            client.newCall(request).execute().use { response ->
                if (response.code != 200) return@use ReleaseCheck.evaluate(current, response.code, null)
                val source = response.body?.source()
                    ?: return@use UpdateResult.Failed("empty reply from GitHub")
                if (source.request(ReleaseCheck.MAX_REPLY_BYTES + 1)) {
                    return@use UpdateResult.Failed("the reply from GitHub is too large")
                }
                ReleaseCheck.evaluate(current, 200, source.buffer.readUtf8())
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
