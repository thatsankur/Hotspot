package com.example.wgrelay.hotspot

import java.net.Inet4Address
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Ipv4PrefixTest {
    @Test
    fun fullTunnelKeepsAdjacentAddressesAndExcludesHotspotSubnet() {
        val hotspot = Ipv4Prefix(ipv4("192.168.136.134"), 24)
        val vpnRoutes = Ipv4Prefix(ipv4("0.0.0.0"), 0).excluding(hotspot)

        assertEquals("192.168.136.0/24", hotspot.toString())
        assertEquals(24, vpnRoutes.size)
        assertTrue(vpnRoutes.any { it.contains(ipv4("192.168.135.255")) })
        assertTrue(vpnRoutes.any { it.contains(ipv4("192.168.137.0")) })
        assertFalse(vpnRoutes.any { it.contains(ipv4("192.168.136.0")) })
        assertFalse(vpnRoutes.any { it.contains(ipv4("192.168.136.255")) })
        assertTrue(Ipv4Prefix(ipv4("192.168.136.134"), 32).excluding(hotspot).isEmpty())
    }

    private fun ipv4(address: String): Inet4Address = InetAddress.getByName(address) as Inet4Address
}
