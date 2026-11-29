package io.github.androidimdad.agypocket.net

import io.github.androidimdad.agypocket.protocol.PairingUri
import io.github.androidimdad.agypocket.protocol.PairingUriResult
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Pairs with a real `agy-pocket` daemon. Skipped unless AGY_POCKET_INTEROP_URI holds a
 * fresh pairing link, for example:
 *
 * ```
 * agy-pocket daemon --dir "$TMPDIR/interop" --bind 127.0.0.1 --port 47360 &
 * AGY_POCKET_INTEROP_URI="$(agy-pocket pair --dir "$TMPDIR/interop" | grep '^agypocket://')" \
 *   ./gradlew --no-daemon testDebugUnitTest --tests '*RealDaemonInteropTest*'
 * ```
 */
class RealDaemonInteropTest {
    @Test
    fun pairsWithTheRustDaemon() = runBlocking {
        val uri = System.getenv("AGY_POCKET_INTEROP_URI")
        assumeTrue("set AGY_POCKET_INTEROP_URI to run", !uri.isNullOrBlank())
        val parsed = PairingUri.parse(uri!!)
        assertTrue("pairing link parses: $parsed", parsed is PairingUriResult.Valid)
        val info = (parsed as PairingUriResult.Valid).info

        val client = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).build()
        try {
            val outcome = PairingClient(client).pair(info, "interop-test")
            assertTrue("paired: $outcome", outcome is PairingClient.Outcome.Success)
            outcome as PairingClient.Outcome.Success
            assertTrue(outcome.paired.deviceId.startsWith("d_"))
            assertEquals(43, outcome.paired.deviceSecret.length)
            assertEquals(info.name, outcome.paired.macName)
            assertEquals(1, outcome.welcome?.v)

            // The same link a second time: the daemon refuses the used token.
            val again = PairingClient(client).pair(info, "interop-test-2")
            assertTrue("reuse rejected: $again", again is PairingClient.Outcome.Rejected)
            assertEquals("token_used", (again as PairingClient.Outcome.Rejected).code)
        } finally {
            client.dispatcher.executorService.shutdown()
        }
    }
}
