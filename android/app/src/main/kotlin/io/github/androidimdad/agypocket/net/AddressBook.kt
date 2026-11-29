package io.github.androidimdad.agypocket.net

import io.github.androidimdad.agypocket.protocol.HostPort

/**
 * Merges the address list a Mac sends in each `welcome` into the addresses stored for
 * it, so a DHCP change on the Mac does not strand the phone (PROTOCOL.md, Addresses).
 *
 * Order: the Mac's current list first (its order), then the address that last worked if
 * the list lacks it, then the older stored addresses; no duplicates, at most [MAX_ADDRS].
 * Older addresses stay because the Mac only lists the networks it is on right now: a
 * phone that knew the home address and connects from the office over Tailscale should
 * still find the Mac at home. Entries that are not `ipv4:port` are dropped.
 */
object AddressBook {
    const val MAX_ADDRS = 8

    fun merge(stored: List<String>, advertised: List<String>, lastGood: String?): List<String> {
        val out = LinkedHashSet<String>()
        fun add(text: String?) {
            val addr = text?.let { HostPort.parseIpv4(it.trim()) } ?: return
            if (out.size < MAX_ADDRS) out += addr.toString()
        }
        advertised.forEach(::add)
        add(lastGood)
        stored.forEach(::add)
        return out.toList()
    }
}
