package io.github.androidimdad.agypocket.update

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** A published agy-pocket release. */
data class Release(val version: SemVer, val url: String)

/** What one update check found. */
sealed interface UpdateResult {
    /** The latest release is not newer than this build. */
    data class UpToDate(val latest: SemVer) : UpdateResult

    /** A newer release exists. */
    data class Available(val release: Release) : UpdateResult

    /** GitHub has no published release (404), or sent a draft or prerelease. */
    data object NoRelease : UpdateResult

    /** The check did not work: network, HTTP status or an unexpected reply. */
    data class Failed(val reason: String) : UpdateResult
}

/**
 * The update check's decisions, without the network: the GitHub `releases/latest`
 * reply and the version comparison. [UpdateChecker] makes the request.
 */
object ReleaseCheck {
    const val LATEST_URL = "https://api.github.com/repos/android-imdad/agy-pocket/releases/latest"
    const val ACCEPT = "application/vnd.github+json"

    /** Only release pages under this prefix are opened. */
    const val RELEASES_PAGE_PREFIX = "https://github.com/android-imdad/agy-pocket/releases/"

    /** Replies larger than this are an error. */
    const val MAX_REPLY_BYTES: Long = 2L shl 20

    fun userAgent(version: String): String = "agy-pocket/$version"

    @Serializable
    private data class GitHubRelease(
        @SerialName("tag_name") val tagName: String,
        @SerialName("html_url") val htmlUrl: String,
        val draft: Boolean = false,
        val prerelease: Boolean = false,
    )

    private val json = Json { ignoreUnknownKeys = true }

    fun isReleasePage(url: String): Boolean =
        url.length > RELEASES_PAGE_PREFIX.length &&
            url.length <= 512 &&
            url.startsWith(RELEASES_PAGE_PREFIX) &&
            url.all { it in '!'..'~' && it !in "\"'\\<>" }

    /** Turns an HTTP status and body into a result for the running [current] version. */
    fun evaluate(current: SemVer, status: Int, body: String?): UpdateResult = when (status) {
        200 -> parse(body.orEmpty(), current)
        404 -> UpdateResult.NoRelease
        else -> UpdateResult.Failed("GitHub answered HTTP $status")
    }

    private fun parse(body: String, current: SemVer): UpdateResult {
        val release = try {
            json.decodeFromString(GitHubRelease.serializer(), body)
        } catch (e: SerializationException) {
            return UpdateResult.Failed("unexpected reply from GitHub")
        } catch (e: IllegalArgumentException) {
            return UpdateResult.Failed("unexpected reply from GitHub")
        }
        if (release.draft || release.prerelease) return UpdateResult.NoRelease
        val version = SemVer.parse(release.tagName)
            ?: return UpdateResult.Failed("the release tag ${release.tagName} is not a version")
        if (!isReleasePage(release.htmlUrl)) return UpdateResult.Failed("unexpected release page")
        return if (version > current) {
            UpdateResult.Available(Release(version, release.htmlUrl))
        } else {
            UpdateResult.UpToDate(version)
        }
    }
}

/** When automatic checks run while the connection service runs: at most once per [INTERVAL_MILLIS]. */
object UpdatePolicy {
    const val INTERVAL_MILLIS: Long = 24L * 60 * 60 * 1000

    /** The service looks at the clock at least this often (the phone may have slept). */
    const val MAX_WAIT_MILLIS: Long = 60L * 60 * 1000

    /** A clock set back before the last check counts as due, so it can't block checks. */
    fun isDue(nowMillis: Long, lastCheckMillis: Long, autoCheck: Boolean): Boolean =
        autoCheck &&
            (lastCheckMillis <= 0 || nowMillis < lastCheckMillis || nowMillis - lastCheckMillis >= INTERVAL_MILLIS)

    /** How long the service waits before it asks [isDue] again. */
    fun waitMillis(nowMillis: Long, lastCheckMillis: Long, autoCheck: Boolean): Long = when {
        !autoCheck -> MAX_WAIT_MILLIS
        isDue(nowMillis, lastCheckMillis, autoCheck) -> 0
        else -> minOf(INTERVAL_MILLIS - (nowMillis - lastCheckMillis), MAX_WAIT_MILLIS)
    }
}
