package me.rerere.rikkihub.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Inet4Address
import java.net.InetAddress

class NsdServiceRegistrarTest {
    private fun ipv4(text: String): Inet4Address =
        InetAddress.getByName(text) as Inet4Address

    private fun candidate(
        name: String,
        vararg ips: String,
        isUp: Boolean = true,
        isLoopback: Boolean = false,
        isPointToPoint: Boolean = false,
    ) = NetworkInterfaceCandidate(
        name = name,
        isUp = isUp,
        isLoopback = isLoopback,
        isPointToPoint = isPointToPoint,
        addresses = ips.map(InetAddress::getByName),
    )

    @Test
    fun `wifi interface resolves private ipv4 and skips loopback and link local`() {
        val selected = selectFallbackLanIpv4(
            listOf(
                candidate("lo", "127.0.0.1", isLoopback = true),
                candidate("wlan0", "169.254.8.12", "fe80::1", "192.168.1.23"),
            )
        )

        assertEquals(ipv4("192.168.1.23"), selected)
    }

    @Test
    fun `vpn tunnel and cellular interfaces are excluded in favor of wifi lan`() {
        assertTrue(isExcludedNonLanInterfaceName("tun0"))
        assertTrue(isExcludedNonLanInterfaceName("rmnet_data0"))
        assertFalse(isExcludedNonLanInterfaceName("wlan0"))

        val selected = selectFallbackLanIpv4(
            listOf(
                candidate("tun0", "172.19.0.1"),
                candidate("rmnet_data0", "10.35.12.9"),
                candidate("wlan0", "192.168.31.88"),
            )
        )

        assertEquals(ipv4("192.168.31.88"), selected)
    }

    @Test
    fun `phone hotspot ap and usb tethering resolve when wifi sta is down`() {
        val hotspotSelected = selectFallbackLanIpv4(
            listOf(
                candidate("rmnet_data1", "10.20.30.40"),
                candidate("wlan0", "192.168.1.23", isUp = false),
                candidate("ap0", "192.168.43.1"),
            )
        )
        assertEquals(ipv4("192.168.43.1"), hotspotSelected)

        val samsungHotspotSelected = selectFallbackLanIpv4(
            listOf(
                candidate("rmnet0", "10.8.0.2"),
                candidate("swlan0", "192.168.136.1"),
            )
        )
        assertEquals(ipv4("192.168.136.1"), samsungHotspotSelected)

        val usbTetheringSelected = selectFallbackLanIpv4(
            listOf(
                candidate("ccmni0", "10.99.1.5"),
                candidate("rndis0", "192.168.42.129"),
            )
        )
        assertEquals(ipv4("192.168.42.129"), usbTetheringSelected)

        val ncmTetheringSelected = selectFallbackLanIpv4(
            listOf(
                candidate("ncm0", "192.168.42.1"),
            )
        )
        assertEquals(ipv4("192.168.42.1"), ncmTetheringSelected)
    }

    @Test
    fun `point to point and inactive interfaces do not resolve`() {
        val selected = selectFallbackLanIpv4(
            listOf(
                candidate("ppp0", "192.168.100.2", isPointToPoint = true),
                candidate("wlan0", "192.168.1.5", isUp = false),
            )
        )

        assertNull(selected)
    }
}
