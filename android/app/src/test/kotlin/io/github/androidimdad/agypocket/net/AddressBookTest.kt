package io.github.androidimdad.agypocket.net

import org.junit.Assert.assertEquals
import org.junit.Test

class AddressBookTest {
    @Test
    fun theMacsCurrentListComesFirstThenLastGoodThenOlderOnes() {
        // The Mac got a new DHCP lease and joined Tailscale; the phone last used the old LAN address.
        val merged = AddressBook.merge(
            stored = listOf("192.168.1.20:47347", "10.0.0.5:47347"),
            advertised = listOf("192.168.1.37:47347", "100.101.102.103:47347"),
            lastGood = "192.168.1.20:47347",
        )
        assertEquals(
            listOf("192.168.1.37:47347", "100.101.102.103:47347", "192.168.1.20:47347", "10.0.0.5:47347"),
            merged,
        )
    }

    @Test
    fun theLastGoodAddressStaysEvenWhenTheMacNoLongerListsIt() {
        val merged = AddressBook.merge(
            stored = emptyList(),
            advertised = listOf("192.168.1.37:47347"),
            lastGood = "100.101.102.103:47347",
        )
        assertEquals(listOf("192.168.1.37:47347", "100.101.102.103:47347"), merged)
    }

    @Test
    fun duplicatesAndBadEntriesGoAndTheListIsCapped() {
        val merged = AddressBook.merge(
            stored = (1..10).map { "10.0.0.$it:47347" } + "not an address",
            advertised = listOf("10.0.0.3:47347", "[::1]:47347", " 10.0.0.3:47347 "),
            lastGood = "10.0.0.9:47347",
        )
        assertEquals(AddressBook.MAX_ADDRS, merged.size)
        assertEquals(listOf("10.0.0.3:47347", "10.0.0.9:47347", "10.0.0.1:47347", "10.0.0.2:47347"), merged.take(4))
        assertEquals(merged.distinct(), merged)
    }

    @Test
    fun anEmptyWelcomeListKeepsWhatWasStored() {
        val stored = listOf("192.168.1.20:47347", "10.0.0.5:47347")
        assertEquals(stored, AddressBook.merge(stored, emptyList(), lastGood = null))
    }
}
