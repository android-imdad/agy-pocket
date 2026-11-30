package io.github.androidimdad.agypocket.net

import io.github.androidimdad.agypocket.protocol.ChatEvent
import io.github.androidimdad.agypocket.protocol.ErrorMessage
import io.github.androidimdad.agypocket.protocol.Event
import io.github.androidimdad.agypocket.protocol.HostPort
import io.github.androidimdad.agypocket.protocol.PairingInfo
import io.github.androidimdad.agypocket.protocol.PairingUri
import io.github.androidimdad.agypocket.protocol.PairingUriResult
import io.github.androidimdad.agypocket.protocol.Screen
import io.github.androidimdad.agypocket.protocol.Welcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Pairs with real `agy-pocket` daemons, connects through the address race, checks the
 * welcome's address list, then unpairs. Skipped unless AGY_POCKET_INTEROP_URI holds a
 * fresh pairing link; AGY_POCKET_INTEROP_URI_2 may name a second daemon (two Macs), for
 * example:
 *
 * ```
 * agy-pocket daemon --dir "$TMPDIR/interop" --bind 127.0.0.1 --port 47360 &
 * agy-pocket daemon --dir "$TMPDIR/interop2" --bind 127.0.0.1 --port 47361 --name "Test Mac 2" &
 * AGY_POCKET_INTEROP_URI="$(agy-pocket pair --dir "$TMPDIR/interop" | grep '^agypocket://')" \
 * AGY_POCKET_INTEROP_URI_2="$(agy-pocket pair --dir "$TMPDIR/interop2" | grep '^agypocket://')" \
 *   ./gradlew --no-daemon testDebugUnitTest --tests '*RealDaemonInteropTest*'
 * ```
 */
class RealDaemonInteropTest {
    private class Host(val creds: MacConnection.Credentials) : MacConnection.Host {
        val statuses = CopyOnWriteArrayList<LinkStatus>()
        val welcomes = CopyOnWriteArrayList<Welcome>()
        val advertised = CopyOnWriteArrayList<List<String>>()

        override suspend fun credentials(macId: String) = creds
        override suspend fun saveCursor(macId: String, epoch: String, ack: Long) = Unit
        override suspend fun saveLastGoodAddr(macId: String, addr: HostPort) = Unit
        override suspend fun saveAdvertisedAddrs(macId: String, addrs: List<String>) {
            advertised += addrs
        }
        override suspend fun saveBlocked(macId: String, code: String) = Unit
        override fun subscriptions(macId: String) = emptyList<String>()
        override fun onStatus(macId: String, status: LinkStatus) {
            statuses += status
        }
        override fun onWelcome(macId: String, welcome: Welcome, epochChanged: Boolean) {
            welcomes += welcome
        }
        override fun onEvent(macId: String, event: Event, replayed: Boolean) = Unit
        override fun onCaughtUp(macId: String) = Unit
        override fun onScreen(macId: String, screen: Screen) = Unit
        override fun onChat(macId: String, event: ChatEvent) = Unit
        override fun onServerError(macId: String, error: ErrorMessage) = Unit
    }

    @Test
    fun pairsConnectsAndUnpairsWithTheRustDaemons() = runBlocking<Unit> {
        val uris = listOfNotNull(System.getenv("AGY_POCKET_INTEROP_URI"), System.getenv("AGY_POCKET_INTEROP_URI_2"))
            .filter { it.isNotBlank() }
        assumeTrue("set AGY_POCKET_INTEROP_URI to run", uris.isNotEmpty())
        val client = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).build()
        val executor = Executors.newSingleThreadExecutor()
        val scope = CoroutineScope(SupervisorJob() + executor.asCoroutineDispatcher())
        try {
            val infos = uris.map { uri ->
                val parsed = PairingUri.parse(uri)
                assertTrue("pairing link parses: $parsed", parsed is PairingUriResult.Valid)
                (parsed as PairingUriResult.Valid).info
            }
            // Two Macs at once, as one phone would.
            infos.map { info -> async { roundTrip(info, client, scope) } }.awaitAll()
        } finally {
            scope.cancel()
            executor.shutdown()
            client.dispatcher.executorService.shutdown()
        }
    }

    private suspend fun roundTrip(info: PairingInfo, client: OkHttpClient, scope: CoroutineScope) {
        val outcome = PairingClient(client).pair(info, "interop-test")
        assertTrue("paired: $outcome", outcome is PairingClient.Outcome.Success)
        outcome as PairingClient.Outcome.Success
        assertTrue(outcome.paired.deviceId.startsWith("d_"))
        assertEquals(43, outcome.paired.deviceSecret.length)
        assertEquals(info.name, outcome.paired.macName)
        assertEquals(1, outcome.welcome?.v)
        assertEquals("welcome repeats the link's addresses", info.addrs.map { it.toString() }, outcome.welcome?.addrs)

        // The same link a second time: the daemon refuses the used token.
        val again = PairingClient(client).pair(info, "interop-test-2")
        assertTrue("reuse rejected: $again", again is PairingClient.Outcome.Rejected)
        assertEquals("token_used", (again as PairingClient.Outcome.Rejected).code)

        // Reconnect through the address race with hello.
        val creds = MacConnection.Credentials(info.addrs, info.pin, outcome.paired.deviceId, outcome.paired.deviceSecret, null)
        val host = Host(creds)
        val connection = MacConnection(outcome.paired.macId, null, 0, host, client, scope)
        withContext(scope.coroutineContext) { connection.start() }
        eventually(10_000) { host.statuses.lastOrNull() as? LinkStatus.Connected }
        assertEquals(info.addrs.map { it.toString() }, host.advertised.single())

        // Forget on the phone tells the Mac; afterwards the Mac no longer knows the device.
        assertTrue("unpaired", withContext(scope.coroutineContext) { connection.unpair() })
        connection.stop()
        val after = Host(creds)
        val retry = MacConnection(outcome.paired.macId, null, 0, after, client, scope)
        withContext(scope.coroutineContext) { retry.start() }
        assertEquals(LinkStatus.Blocked("auth_failed"), eventually(10_000) { after.statuses.lastOrNull() as? LinkStatus.Blocked })
        retry.stop()
    }
}
