package tv.own.owntv.core.network

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalNetworkRouteTest {
    @Test
    fun `private and link-local addresses are local`() {
        listOf("192.168.4.44", "10.0.0.5", "172.16.1.1", "172.31.255.254", "169.254.3.3", "fd12::1", "[fe80::1]")
            .forEach { assertTrue(it, LocalNetworkRoute.isLocalHost(it)) }
    }

    @Test
    fun `home names are local`() {
        listOf("imac", "IMAC", "laptop.local", "nas.lan", "box.home").forEach { assertTrue(it, LocalNetworkRoute.isLocalHost(it)) }
    }

    @Test
    fun `public addresses and names are not`() {
        listOf("8.8.8.8", "172.32.0.1", "192.169.1.1", "nas.example.com", "2001:db8::1", "", "300.1.1.1")
            .forEach { assertFalse(it, LocalNetworkRoute.isLocalHost(it)) }
    }
}
