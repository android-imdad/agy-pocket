package io.github.androidimdad.agypocket.net

import io.github.androidimdad.agypocket.protocol.HostPort
import javax.net.SocketFactory

/** What kind of address the Mac advertised. */
enum class AddrKind {
    /** RFC 1918: 10/8, 172.16/12, 192.168/16. */
    LAN,

    /** 169.254/16. */
    LINK_LOCAL,

    /** 100.64.0.0/10, the range Tailscale assigns. */
    TAILSCALE,

    OTHER,
}

/** The path a connection takes to the Mac, as the Macs screen names it. */
enum class Via { WIFI, ETHERNET, TAILSCALE, NETWORK }

/** A transport of an Android network, reduced to what the choice needs. */
enum class NetTransport { WIFI, ETHERNET, CELLULAR, VPN, OTHER }

/** An IPv4 address with its prefix length, from a network's link addresses. */
data class Ipv4Prefix(val address: String, val length: Int) {
    fun contains(host: String): Boolean {
        val a = DialPlan.ipv4ToInt(address) ?: return false
        val b = DialPlan.ipv4ToInt(host) ?: return false
        if (length !in 0..32) return false
        val mask = if (length == 0) 0 else -1 shl (32 - length)
        return (a and mask) == (b and mask)
    }
}

/** An Android network as the choice sees it: an id (the network handle), transports and IPv4 prefixes. */
data class LocalNetwork(val id: Long, val transports: Set<NetTransport>, val prefixes: List<Ipv4Prefix>)

/** Which network to open a socket on: [networkId] null means Android's default network. */
data class DialChoice(val networkId: Long?, val via: Via)

/**
 * Decides which Android network a connection to an address goes over (PROTOCOL.md,
 * Reaching the Mac). Free of Android types so it runs on the JVM in unit tests.
 *
 * Android routes over its default network, which is mobile data when the Wi-Fi has no
 * internet access; the Mac's LAN address is unreachable that way. So RFC 1918 and
 * link-local addresses go over a Wi-Fi or Ethernet network, validated or not: first one
 * whose subnet holds the address, else any Wi-Fi, else any Ethernet. Tailscale and other
 * addresses use the default network, which is Tailscale's VPN while Tailscale is on.
 */
object DialPlan {
    fun kindOf(host: String): AddrKind {
        val ip = ipv4ToInt(host) ?: return AddrKind.OTHER
        val a = ip ushr 24
        val b = (ip ushr 16) and 0xff
        return when {
            a == 10 -> AddrKind.LAN
            a == 172 && b in 16..31 -> AddrKind.LAN
            a == 192 && b == 168 -> AddrKind.LAN
            a == 169 && b == 254 -> AddrKind.LINK_LOCAL
            a == 100 && (b and 0xc0) == 64 -> AddrKind.TAILSCALE
            else -> AddrKind.OTHER
        }
    }

    fun choose(host: String, networks: List<LocalNetwork>): DialChoice = when (kindOf(host)) {
        AddrKind.TAILSCALE -> DialChoice(null, Via.TAILSCALE)
        AddrKind.OTHER -> DialChoice(null, Via.NETWORK)
        AddrKind.LAN, AddrKind.LINK_LOCAL -> {
            // A VPN that also carries Wi-Fi is not the Wi-Fi itself.
            val local = networks.filter {
                NetTransport.VPN !in it.transports &&
                    (NetTransport.WIFI in it.transports || NetTransport.ETHERNET in it.transports)
            }
            val pick = local.firstOrNull { net -> net.prefixes.any { it.contains(host) } }
                ?: local.firstOrNull { NetTransport.WIFI in it.transports }
                ?: local.firstOrNull()
            when {
                pick == null -> DialChoice(null, Via.NETWORK)
                NetTransport.WIFI in pick.transports -> DialChoice(pick.id, Via.WIFI)
                else -> DialChoice(pick.id, Via.ETHERNET)
            }
        }
    }

    /** `a.b.c.d` as a 32-bit int, or null. */
    fun ipv4ToInt(host: String): Int? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        var out = 0
        for (part in parts) {
            if (part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' }) return null
            val n = part.toInt()
            if (n > 255) return null
            out = (out shl 8) or n
        }
        return out
    }
}

/** A dial decision with the socket factory that carries it out. */
data class Route(val via: Via, val socketFactory: SocketFactory?)

/** Decides how to dial each address. The Android implementation binds sockets to a network. */
fun interface Dialer {
    fun route(addr: HostPort): Route

    companion object {
        /** No binding: Android's default network for everything (tests, and before networks are known). */
        val DEFAULT = Dialer { addr -> Route(DialPlan.choose(addr.host, emptyList()).via, null) }
    }
}
