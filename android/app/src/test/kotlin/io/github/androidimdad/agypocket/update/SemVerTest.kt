package io.github.androidimdad.agypocket.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SemVerTest {
    private fun v(s: String) = requireNotNull(SemVer.parse(s)) { "$s parses" }

    @Test
    fun parses() {
        assertEquals(SemVer(1, 2, 3), v("v1.2.3"))
        assertEquals(listOf("rc", "1"), v("0.1.0-rc.1").pre)
        assertEquals(v("1.0.0"), v("1.0.0+build.5"))
        assertEquals("2.0.0-beta.2", v(" v2.0.0-beta.2+x ").toString())
        assertTrue(v("0.3.0-rc.1").isPreRelease)
        assertFalse(v("0.3.0+build.5").isPreRelease)
        for (bad in listOf(
            "", "v", "1", "1.2", "1.2.3.4", "1.2.x", "1..3", "-1.2.3", "1.2.3-", "1.2.3-a..b",
            "1.2.3-a_b", "vv1.2.3", "1.2.3 4", "99999999999999999999.0.0",
        )) {
            assertNull(bad, SemVer.parse(bad))
        }
    }

    @Test
    fun followsSemverPrecedence() {
        // The example chain from semver.org, section 11.
        val chain = listOf(
            "1.0.0-alpha", "1.0.0-alpha.1", "1.0.0-alpha.beta", "1.0.0-beta", "1.0.0-beta.2",
            "1.0.0-beta.11", "1.0.0-rc.1", "1.0.0", "1.0.1", "1.1.0", "1.10.0", "2.0.0",
        )
        chain.zipWithNext().forEach { (a, b) ->
            assertTrue("$a < $b", v(a) < v(b))
            assertTrue("$b > $a", v(b) > v(a))
        }
        assertEquals(0, v("0.9.0").compareTo(v("v0.9.0")))
        assertTrue(v("0.10.0") > v("0.9.99"))
        assertTrue(v("1.0.0-rc.99999999999999999999") > v("1.0.0-rc.9"))
    }
}
