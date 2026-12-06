package wifi.sharemy.gateway

import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AddressPolicyTest {
    private val policy = AddressPolicy()

    private fun allowed(ip: String) = policy.isAllowedAddress(InetAddress.getByName(ip))

    @Test
    fun `home, phone and ISP-internal addresses are blocked`() {
        listOf(
            "192.168.0.1", "192.168.49.1", "10.0.0.1", "10.255.255.255", "172.16.0.1", "172.31.255.255",
            "127.0.0.1", "127.8.8.8", "169.254.169.254", "100.64.0.1", "100.127.255.255", "0.0.0.0",
            "224.0.0.251", "239.255.255.250", "255.255.255.255", "198.18.0.1", "192.0.2.10",
        ).forEach { assertFalse(allowed(it), "$it should be blocked") }
    }

    @Test
    fun `IPv6 local ranges are blocked`() {
        listOf("::", "::1", "fe80::1", "fd12:3456::1", "fc00::1", "ff02::1", "2001:db8::1", "fec0::1", "2001::1")
            .forEach { assertFalse(allowed(it), "$it should be blocked") }
    }

    @Test
    fun `IPv6 wrappers around private IPv4 are blocked`() {
        listOf(
            "::ffff:192.168.1.1",     // IPv4-mapped
            "::192.168.1.1",          // IPv4-compatible
            "64:ff9b::c0a8:101",      // NAT64 of 192.168.1.1
            "2002:c0a8:101::1",       // 6to4 of 192.168.1.1
            "2002:7f00:1::1",         // 6to4 of 127.0.0.1
        ).forEach { assertFalse(allowed(it), "$it should be blocked") }
    }

    @Test
    fun `public addresses are allowed`() {
        listOf("8.8.8.8", "1.1.1.1", "41.90.64.1", "172.32.0.1", "100.128.0.1", "2606:4700:4700::1111", "64:ff9b::808:808")
            .forEach { assertTrue(allowed(it), "$it should be allowed") }
    }

    @Test
    fun `host's own public addresses can be blocked`() {
        val own = InetAddress.getByName("41.90.64.77")
        val p = AddressPolicy(extraBlocked = listOf(own))
        assertFalse(p.isAllowedAddress(own))
        assertTrue(p.isAllowedAddress(InetAddress.getByName("41.90.64.78")))
    }

    @Test
    fun `risky ports are blocked`() {
        listOf(0, 25, 445, 139, 65536, -1).forEach { assertFalse(policy.isAllowedPort(it), "port $it") }
        listOf(80, 443, 53, 8080, 993).forEach { assertTrue(policy.isAllowedPort(it), "port $it") }
    }

    @Test
    fun `literal parser never treats hostnames as literals`() {
        listOf("example.com", "localhost", "1.2.3", "1.2.3.4.5", "256.1.1.1", "", "g00gle.com", "abc").forEach {
            assertTrue(parseLiteralOrNull(it) == null, "$it is not a literal")
        }
    }
}
