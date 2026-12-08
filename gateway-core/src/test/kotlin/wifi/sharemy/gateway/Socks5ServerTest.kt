package wifi.sharemy.gateway

import java.io.DataInputStream
import java.net.InetAddress
import java.net.Socket
import java.time.Duration
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class Socks5ServerTest {
    private val clock = MutableClock()
    private val registry = GuestRegistry(clock)
    private val echo = EchoServer()
    private val net = FakeNet(echo.port)
    private val records = mutableListOf<ConnectionRecord>()
    private val gateway = Gateway(
        registry, resolver = net.resolver, connector = net.connector,
        log = { synchronized(records) { records += it } }, sweepInterval = Duration.ofMillis(50),
    )
    private val server = Socks5Server(gateway, InetAddress.getLoopbackAddress()).start()

    @AfterTest
    fun tearDown() {
        server.close(); gateway.close(); echo.close()
    }

    /** Minimal SOCKS5 client. Returns the open socket and the reply code. */
    private fun connect(creds: GuestCredentials?, host: String, port: Int = 443, cmd: Int = 1): Pair<Socket, Int> {
        val s = Socket(InetAddress.getLoopbackAddress(), server.localPort)
        s.soTimeout = 5000
        val out = s.getOutputStream()
        val input = DataInputStream(s.getInputStream())
        if (creds == null) {
            out.write(byteArrayOf(5, 1, 0)) // offer "no authentication" only
            input.readUnsignedByte()
            return s to input.readUnsignedByte()
        }
        out.write(byteArrayOf(5, 1, 2))
        check(input.readUnsignedByte() == 5); check(input.readUnsignedByte() == 2)
        val u = creds.username.toByteArray(); val p = creds.password.toByteArray()
        out.write(byteArrayOf(1, u.size.toByte()) + u + byteArrayOf(p.size.toByte()) + p)
        input.readUnsignedByte()
        val auth = input.readUnsignedByte()
        if (auth != 0) return s to (0x100 + auth)
        val h = host.toByteArray()
        out.write(byteArrayOf(5, cmd.toByte(), 0, 3, h.size.toByte()) + h + byteArrayOf((port shr 8).toByte(), port.toByte()))
        val reply = ByteArray(10).also(input::readFully)
        return s to reply[1].toInt()
    }

    private fun roundTrip(s: Socket, text: String): String {
        s.getOutputStream().write(text.toByteArray())
        val buf = ByteArray(text.length)
        DataInputStream(s.getInputStream()).readFully(buf)
        return String(buf)
    }

    @Test
    fun `guest reaches a public site`() {
        val creds = registry.add("Amina", GuestLimits())
        val (s, code) = connect(creds, "example.test")
        assertEquals(0, code)
        assertEquals("hello", roundTrip(s, "hello"))
        s.close()
    }

    @Test
    fun `no authentication is refused`() {
        val (_, method) = connect(null, "example.test")
        assertEquals(0xFF, method)
    }

    @Test
    fun `wrong password is refused`() {
        val creds = registry.add("Amina", GuestLimits())
        val (_, code) = connect(GuestCredentials(creds.username, "wrong-password!!"), "example.test")
        assertEquals(0x101, code)
    }

    @Test
    fun `home router and phone addresses are refused, and never dialled`() {
        val creds = registry.add("Amina", GuestLimits())
        for (target in listOf("192.168.1.1", "10.0.0.1", "127.0.0.1", "169.254.169.254", "::1", "rebind.test", "localhost")) {
            val (_, code) = connect(creds, target, 80)
            assertTrue(code != 0, "$target must be refused")
        }
        assertTrue(net.dialled.isEmpty(), "Nothing should have been dialled: ${net.dialled}")
    }

    @Test
    fun `name with a mix of private and public answers only dials the public one`() {
        val creds = registry.add("Amina", GuestLimits())
        val (s, code) = connect(creds, "mixed.test")
        assertEquals(0, code)
        assertEquals(listOf(FakeNet.PUBLIC), net.dialled.map { it.address.hostAddress })
        s.close()
    }

    @Test
    fun `SMTP port is refused`() {
        val creds = registry.add("Amina", GuestLimits())
        assertEquals(2, connect(creds, "example.test", 25).second)
    }

    @Test
    fun `BIND and UDP are not supported`() {
        val creds = registry.add("Amina", GuestLimits())
        assertEquals(7, connect(creds, "example.test", cmd = 2).second)
        assertEquals(7, connect(creds, "example.test", cmd = 3).second)
    }

    @Test
    fun `data limit cuts the connection`() {
        val creds = registry.add("Amina", GuestLimits(dataBytes = 100_000))
        val (s, code) = connect(creds, "example.test")
        assertEquals(0, code)
        val chunk = "x".repeat(10_000)
        var closed = false
        repeat(20) {
            if (!closed) {
                try { roundTrip(s, chunk) } catch (e: Exception) { closed = true }
            }
        }
        assertTrue(closed, "Connection should close once 100 KB is used")
        assertTrue(registry.find(creds.username)!!.bytesUsed >= 100_000)
        assertTrue(connect(creds, "example.test").second != 0, "New connections refused after the limit")
    }

    @Test
    fun `time limit closes an idle open connection`() {
        val creds = registry.add("Amina", GuestLimits(duration = Duration.ofMinutes(30)))
        val (s, code) = connect(creds, "example.test")
        assertEquals(0, code)
        assertEquals("hi", roundTrip(s, "hi"))
        clock.advance(Duration.ofMinutes(31))
        Thread.sleep(300)
        assertEquals(-1, runCatching { s.getInputStream().read() }.getOrDefault(-1))
    }

    @Test
    fun `revoking a guest cuts them off immediately`() {
        val creds = registry.add("Amina", GuestLimits())
        val (s, _) = connect(creds, "example.test")
        assertEquals("hi", roundTrip(s, "hi"))
        registry.revoke(creds.username)
        assertEquals(-1, runCatching { s.getInputStream().read() }.getOrDefault(-1))
        val deadline = System.currentTimeMillis() + 2000
        while (gateway.activeConnections(creds.username) > 0 && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertEquals(0, gateway.activeConnections(creds.username))
    }

    @Test
    fun `log holds metadata only`() {
        val creds = registry.add("Amina", GuestLimits())
        val (s, _) = connect(creds, "example.test")
        roundTrip(s, "secret message")
        s.close()
        Thread.sleep(200)
        val r = synchronized(records) { records.last() }
        assertEquals(creds.username, r.username)
        assertEquals("example.test", r.host)
        assertEquals(14L, r.bytesUp)
        assertTrue(!r.toString().contains("secret"))
    }

    @Test
    fun `a signed-in device connects without a password, until access ends`() {
        val creds = registry.add("Amina", GuestLimits(duration = Duration.ofMinutes(30)))
        assertEquals(0xFF, connect(null, "example.test").second, "not signed in yet")
        registry.bindDevice(creds.username, InetAddress.getLoopbackAddress())
        val s = Socket(InetAddress.getLoopbackAddress(), server.localPort).apply { soTimeout = 5000 }
        val out = s.getOutputStream(); val input = DataInputStream(s.getInputStream())
        out.write(byteArrayOf(5, 1, 0))
        assertEquals(5, input.readUnsignedByte()); assertEquals(0, input.readUnsignedByte())
        val h = "example.test".toByteArray()
        out.write(byteArrayOf(5, 1, 0, 3, h.size.toByte()) + h + byteArrayOf(1, 187.toByte()))
        assertEquals(0, ByteArray(10).also(input::readFully)[1].toInt())
        assertEquals("hi", roundTrip(s, "hi"))
        s.close()
        clock.advance(Duration.ofMinutes(31))
        assertEquals(0xFF, connect(null, "example.test").second, "expired guests are signed out")
    }

    @Test
    fun `revoking a guest signs their device out`() {
        val creds = registry.add("Amina", GuestLimits())
        registry.bindDevice(creds.username, InetAddress.getLoopbackAddress())
        registry.revoke(creds.username)
        assertEquals(null, registry.guestForDevice(InetAddress.getLoopbackAddress()))
    }

    @Test
    fun `refuses to listen on every interface`() {
        val e = runCatching { Socks5Server(gateway, InetAddress.getByName("0.0.0.0")) }.exceptionOrNull()
        assertTrue(e is IllegalArgumentException)
    }
}
