package wifi.sharemy.gateway

import java.io.DataInputStream
import java.net.InetAddress
import java.net.Socket
import java.time.Duration
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HttpProxyServerTest {
    private val registry = GuestRegistry(MutableClock())
    private val echo = EchoServer()
    private val net = FakeNet(echo.port)
    private val gateway = Gateway(registry, resolver = net.resolver, connector = net.connector, sweepInterval = Duration.ofMillis(50))
    private val server = HttpProxyServer(gateway, InetAddress.getLoopbackAddress()).start()

    @AfterTest
    fun tearDown() {
        server.close(); gateway.close(); echo.close()
    }

    private fun open() = Socket(InetAddress.getLoopbackAddress(), server.localPort).apply { soTimeout = 5000 }

    private fun auth(c: GuestCredentials) =
        "Proxy-Authorization: Basic " + Base64.getEncoder().encodeToString("${c.username}:${c.password}".toByteArray()) + "\r\n"

    private fun statusLine(s: Socket): String {
        val head = HttpProxyServer.readHead(s.getInputStream()) ?: return ""
        return head.lineSequence().first()
    }

    @Test
    fun `missing credentials get 407`() {
        val s = open()
        s.getOutputStream().write("CONNECT example.test:443 HTTP/1.1\r\nHost: example.test:443\r\n\r\n".toByteArray())
        assertTrue(statusLine(s).startsWith("HTTP/1.1 407"))
    }

    @Test
    fun `CONNECT tunnels to a public site`() {
        val c = registry.add("Amina", GuestLimits())
        val s = open()
        s.getOutputStream().write("CONNECT example.test:443 HTTP/1.1\r\n${auth(c)}\r\n".toByteArray())
        assertTrue(statusLine(s).contains(" 200 "))
        s.getOutputStream().write("ping".toByteArray())
        val buf = ByteArray(4).also { DataInputStream(s.getInputStream()).readFully(it) }
        assertEquals("ping", String(buf))
    }

    @Test
    fun `CONNECT to the home router is forbidden`() {
        val c = registry.add("Amina", GuestLimits())
        for (target in listOf("192.168.1.1:80", "[::1]:22", "rebind.test:443", "100.64.0.1:443")) {
            val s = open()
            s.getOutputStream().write("CONNECT $target HTTP/1.1\r\n${auth(c)}\r\n".toByteArray())
            assertTrue(statusLine(s).startsWith("HTTP/1.1 403"), target)
        }
        assertTrue(net.dialled.isEmpty())
    }

    @Test
    fun `plain HTTP is rewritten and the guest's password is not forwarded`() {
        val c = registry.add("Amina", GuestLimits())
        val s = open()
        s.getOutputStream().write(
            "GET http://example.test/news?q=1 HTTP/1.1\r\nHost: example.test\r\n${auth(c)}Proxy-Connection: keep-alive\r\n\r\n".toByteArray(),
        )
        // The echo server sends back exactly what the gateway forwarded upstream.
        val forwarded = HttpProxyServer.readHead(s.getInputStream())!!
        assertTrue(forwarded.startsWith("GET /news?q=1 HTTP/1.1"), forwarded)
        assertFalse(forwarded.contains("Proxy-Authorization", ignoreCase = true))
        assertFalse(forwarded.contains(c.password))
        assertTrue(forwarded.contains("Connection: close"))
    }

    @Test
    fun `plain HTTP to a private address is forbidden`() {
        val c = registry.add("Amina", GuestLimits())
        val s = open()
        s.getOutputStream().write("GET http://192.168.0.1/admin HTTP/1.1\r\n${auth(c)}\r\n".toByteArray())
        assertTrue(statusLine(s).startsWith("HTTP/1.1 403"))
    }

    @Test
    fun `a signed-in device needs no proxy password`() {
        val c = registry.add("Amina", GuestLimits())
        registry.bindDevice(c.username, InetAddress.getLoopbackAddress())
        val s = open()
        s.getOutputStream().write("CONNECT example.test:443 HTTP/1.1\r\n\r\n".toByteArray())
        assertTrue(statusLine(s).contains(" 200 "))
    }

    @Test
    fun `authority parsing`() {
        assertEquals("example.com" to 443, HttpProxyServer.splitAuthority("example.com:443", -1))
        assertEquals("::1" to 22, HttpProxyServer.splitAuthority("[::1]:22", -1))
        assertEquals("example.com" to 80, HttpProxyServer.splitAuthority("example.com", 80))
        assertEquals(null, HttpProxyServer.splitAuthority("example.com", -1))
        assertEquals(null, HttpProxyServer.splitAuthority("::1:22", -1))
        assertEquals(null, HttpProxyServer.splitAuthority("example.com:99999", -1))
    }
}
