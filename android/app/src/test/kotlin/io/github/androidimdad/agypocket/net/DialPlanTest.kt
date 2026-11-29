package io.github.androidimdad.agypocket.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DialPlanTest {
    private val homeWifi = LocalNetwork(101, setOf(NetTransport.WIFI), listOf(Ipv4Prefix("192.168.1.57", 24)))
    private val travelRouter = LocalNetwork(102, setOf(NetTransport.WIFI), listOf(Ipv4Prefix("10.10.0.23", 24)))
    private val ethernet = LocalNetwork(103, setOf(NetTransport.ETHERNET), listOf(Ipv4Prefix("172.20.4.9", 16)))
    private val vpnOverWifi = LocalNetwork(104, setOf(NetTransport.VPN, NetTransport.WIFI), listOf(Ipv4Prefix("100.90.1.2", 32)))

    @Test
    fun addressKinds() {
        assertEquals(AddrKind.LAN, DialPlan.kindOf("10.1.2.3"))
        assertEquals(AddrKind.LAN, DialPlan.kindOf("172.16.0.1"))
        assertEquals(AddrKind.LAN, DialPlan.kindOf("172.31.255.255"))
        assertEquals(AddrKind.OTHER, DialPlan.kindOf("172.32.0.1"))
        assertEquals(AddrKind.LAN, DialPlan.kindOf("192.168.1.20"))
        assertEquals(AddrKind.LINK_LOCAL, DialPlan.kindOf("169.254.10.1"))
        assertEquals(AddrKind.TAILSCALE, DialPlan.kindOf("100.64.0.1"))
        assertEquals(AddrKind.TAILSCALE, DialPlan.kindOf("100.127.1.1"))
        assertEquals(AddrKind.OTHER, DialPlan.kindOf("100.128.0.1"))
        assertEquals(AddrKind.OTHER, DialPlan.kindOf("203.0.113.7"))
        assertEquals(AddrKind.OTHER, DialPlan.kindOf("not-an-ip"))
        assertNull(DialPlan.ipv4ToInt("1.2.3.256"))
        assertNull(DialPlan.ipv4ToInt("1.2.3.+4"))
    }

    @Test
    fun aLanAddressGoesOverTheWifiWhoseSubnetHoldsIt() {
        // Wi-Fi without internet: Android's default is mobile data, but the socket is bound to the Wi-Fi.
        assertEquals(DialChoice(102, Via.WIFI), DialPlan.choose("10.10.0.1", listOf(homeWifi, travelRouter)))
        assertEquals(DialChoice(101, Via.WIFI), DialPlan.choose("192.168.1.20", listOf(travelRouter, homeWifi)))
        assertEquals(DialChoice(103, Via.ETHERNET), DialPlan.choose("172.20.9.9", listOf(homeWifi, ethernet)))
    }

    @Test
    fun aLanAddressOutsideEverySubnetPrefersWifiThenEthernet() {
        assertEquals(DialChoice(101, Via.WIFI), DialPlan.choose("10.0.0.5", listOf(ethernet, homeWifi)))
        assertEquals(DialChoice(103, Via.ETHERNET), DialPlan.choose("10.0.0.5", listOf(ethernet)))
        assertEquals(DialChoice(101, Via.WIFI), DialPlan.choose("169.254.3.4", listOf(homeWifi)))
    }

    @Test
    fun withoutWifiOrEthernetALanAddressUsesTheDefaultNetwork() {
        assertEquals(DialChoice(null, Via.NETWORK), DialPlan.choose("192.168.1.20", emptyList()))
        // A VPN is not the local network, even when it reports Wi-Fi underneath.
        assertEquals(DialChoice(null, Via.NETWORK), DialPlan.choose("192.168.1.20", listOf(vpnOverWifi)))
    }

    @Test
    fun tailscaleAndOtherAddressesUseTheDefaultNetwork() {
        // The default network is Tailscale's VPN while Tailscale is on.
        assertEquals(DialChoice(null, Via.TAILSCALE), DialPlan.choose("100.101.102.103", listOf(homeWifi)))
        assertEquals(DialChoice(null, Via.NETWORK), DialPlan.choose("203.0.113.7", listOf(homeWifi)))
    }

    @Test
    fun prefixesContainTheirSubnetOnly() {
        assertTrue(Ipv4Prefix("192.168.1.57", 24).contains("192.168.1.1"))
        assertFalse(Ipv4Prefix("192.168.1.57", 24).contains("192.168.2.1"))
        assertTrue(Ipv4Prefix("10.0.0.0", 8).contains("10.200.1.1"))
        assertTrue(Ipv4Prefix("0.0.0.0", 0).contains("8.8.8.8"))
        assertFalse(Ipv4Prefix("10.0.0.1", 33).contains("10.0.0.1"))
    }
}
