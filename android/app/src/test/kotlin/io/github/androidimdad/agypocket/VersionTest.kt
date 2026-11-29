package io.github.androidimdad.agypocket

import io.github.androidimdad.agypocket.update.SemVer
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/** The app's version is the project's one version, from mac/Cargo.toml. */
class VersionTest {
    @Test
    fun versionNameIsTheCargoWorkspaceVersion() {
        // Unit tests run in the app module's directory.
        val cargo = File("../../mac/Cargo.toml").readText()
        val section = cargo.substringAfter("\n[workspace.package]").substringBefore("\n[")
        val version = Regex("""(?m)^version\s*=\s*"([^"]+)"""").find(section)!!.groupValues[1]
        assertEquals(version, BuildConfig.VERSION_NAME)
    }

    @Test
    fun versionCodeIsMajorMinorPatch() {
        val v = requireNotNull(SemVer.parse(BuildConfig.VERSION_NAME))
        assertEquals((v.major * 10000 + v.minor * 100 + v.patch).toInt(), BuildConfig.VERSION_CODE)
    }
}
