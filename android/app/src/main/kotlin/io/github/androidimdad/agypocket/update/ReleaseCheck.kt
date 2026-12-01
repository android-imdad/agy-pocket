package io.github.androidimdad.agypocket.update

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/** A published agy-pocket release. */
data class Release(val version: SemVer, val url: String)

/** What one update check found. */
sealed interface UpdateResult {
    /** The latest release is not newer than this build. */
    data class UpToDate(val latest: SemVer) : UpdateResult

    /** A newer release exists. */
    data class Available(val release: Release) : UpdateResult

    /**
     * GitHub has no published release: a 404, a `releases/latest` reply that is a draft
     * or prerelease, or a release list with only drafts.
     */
    data object NoRelease : UpdateResult

    /** The check did not work: network, HTTP status or an unexpected reply. */
    data class Failed(val reason: String) : UpdateResult
}

/**
 * The update check's decisions, without the network: which URL to ask, the GitHub reply
 * and the version comparison. [UpdateChecker] makes the request.
 *
 * A release build asks for [LATEST_URL], which leaves out drafts and prereleases. A
 * pre-release build (a version with a suffix such as `-rc.1`) asks for [LIST_URL], the
 * recent releases with prereleases included, so it also hears about a newer pre-release.
 */
object ReleaseCheck {
    const val LATEST_URL = "https://api.github.com/repos/android-imdad/agy-pocket/releases/latest"

    /** The ten most recent releases, newest first, prereleases included. */
    const val LIST_URL = "https://api.github.com/repos/android-imdad/agy-pocket/releases?per_page=10"
    const val ACCEPT = "application/vnd.github+json"

    /** Only release pages under this prefix are opened. */
    const val RELEASES_PAGE_PREFIX = "https://github.com/android-imdad/agy-pocket/releases/"

    /** Replies larger than this are an error. */
    const val MAX_REPLY_BYTES: Long = 2L shl 20

    fun userAgent(version: String): String = "agy-pocket/$version"

    /** True if the [current] build asks for [LIST_URL] rather than [LATEST_URL]. */
    fun asksForList(current: SemVer): Boolean = current.isPreRelease

    @Serializable
    private data class GitHubRelease(
        @SerialName("tag_name") val tagName: String,
        @SerialName("html_url") val htmlUrl: String,
        val draft: Boolean = false,
        val prerelease: Boolean = false,
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val releaseList = ListSerializer(GitHubRelease.serializer())

    fun isReleasePage(url: String): Boolean =
        url.length > RELEASES_PAGE_PREFIX.length &&
            url.length <= 512 &&
            url.startsWith(RELEASES_PAGE_PREFIX) &&
            url.all { it in '!'..'~' && it !in "\"'\\<>" }

    /** Turns the HTTP status and body of a [LATEST_URL] reply into a result for the [current] build. */
    fun evaluate(current: SemVer, status: Int, body: String?): UpdateResult =
        judge(status) { parse(body.orEmpty(), current) }

    /** Turns the HTTP status and body of a [LIST_URL] reply into a result for the [current] build. */
    fun evaluateList(current: SemVer, status: Int, body: String?): UpdateResult =
        judge(status) { parseList(body.orEmpty(), current) }

    private inline fun judge(status: Int, parse: () -> UpdateResult): UpdateResult = when (status) {
        200 -> parse()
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
        return compare(Release(version, release.htmlUrl), current)
    }

    /**
     * The release with the highest version, drafts left out and prereleases counted.
     * Releases whose tag is not a version, or whose page is not an agy-pocket release
     * page, are skipped; if that leaves none, the reply is unexpected.
     */
    private fun parseList(body: String, current: SemVer): UpdateResult {
        val releases = try {
            json.decodeFromString(releaseList, body)
        } catch (e: SerializationException) {
            return UpdateResult.Failed("unexpected reply from GitHub")
        } catch (e: IllegalArgumentException) {
            return UpdateResult.Failed("unexpected reply from GitHub")
        }
        val published = releases.filterNot { it.draft }
        if (published.isEmpty()) return UpdateResult.NoRelease
        // maxByOrNull keeps the first of equal versions, in GitHub's order (newest first).
        val newest = published
            .mapNotNull { r ->
                val version = SemVer.parse(r.tagName) ?: return@mapNotNull null
                if (isReleasePage(r.htmlUrl)) Release(version, r.htmlUrl) else null
            }
            .maxByOrNull { it.version }
            ?: return UpdateResult.Failed("unexpected reply from GitHub")
        return compare(newest, current)
    }

    private fun compare(release: Release, current: SemVer): UpdateResult =
        if (release.version > current) UpdateResult.Available(release) else UpdateResult.UpToDate(release.version)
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
