package wifi.sharemy.gateway

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.time.Duration
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class FakeSales : Sales {
    var name = "Mama Njeri"
    val offer = PlanOffer("p1", "1 hour", 20, 60, null)
    var status = SaleStatus.PENDING
    var redeems = 0
    val started = mutableListOf<Pair<String, String>>()

    override fun hostName() = name
    override fun offers() = listOf(offer)
    override fun start(planId: String, guestPhone: String): String {
        if (guestPhone == "bad") throw SaleException("Enter a Safaricom number <like this>")
        started += planId to guestPhone
        return "u_purchase${started.size}"
    }
    override fun status(purchaseId: String) = status
    override fun redeem(purchaseId: String): PlanOffer {
        redeems++
        return offer
    }
}

class PortalServerTest {
    private val registry = GuestRegistry(MutableClock())
    private val gateway = Gateway(registry, sweepInterval = Duration.ofMillis(50))
    private val sales = FakeSales()
    private val portal = PortalServer(gateway, InetAddress.getLoopbackAddress(), sales = sales, proxyHost = "192.168.49.1").start()

    @AfterTest
    fun tearDown() {
        portal.close(); gateway.close()
    }

    /** Sends one request from [from] and returns the whole response. */
    private fun request(raw: String, from: String = "127.0.0.1"): String {
        Socket().use { s ->
            s.bind(InetSocketAddress(InetAddress.getByName(from), 0))
            s.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), portal.localPort))
            s.soTimeout = 5000
            s.getOutputStream().write(raw.toByteArray())
            return s.getInputStream().readBytes().toString(Charsets.UTF_8)
        }
    }

    private fun get(path: String, from: String = "127.0.0.1") = request("GET $path HTTP/1.1\r\nHost: x\r\n\r\n", from)

    private fun post(path: String, form: String, from: String = "127.0.0.1") =
        request("POST $path HTTP/1.1\r\nHost: x\r\nContent-Type: application/x-www-form-urlencoded\r\nContent-Length: ${form.length}\r\n\r\n$form", from)

    @Test
    fun `home page lists plans and escapes the host name`() {
        sales.name = "<script>alert(1)</script>"
        val page = get("/")
        assertTrue(page.contains("1 hour"))
        assertTrue(page.contains("KES 20"))
        assertFalse(page.contains("<script>alert"))
        assertTrue(page.contains("&lt;script&gt;"))
        assertTrue(page.contains("Content-Security-Policy: default-src 'none'"))
    }

    @Test
    fun `paying signs the device in and creates exactly one guest`() {
        val r = post("/buy", "plan=p1&phone=0712+345+678")
        assertTrue(r.startsWith("HTTP/1.1 303"))
        assertEquals("p1" to "0712 345 678", sales.started.single())
        val location = Regex("Location: (\\S+)").find(r)!!.groupValues[1]

        assertTrue(get(location).contains("Enter your M-Pesa PIN"))
        assertTrue(registry.all().isEmpty(), "no access before payment is confirmed")

        sales.status = SaleStatus.PAID
        val online = get(location)
        assertTrue(online.contains("You&#39;re online"))
        assertTrue(online.contains("192.168.49.1"))
        val guest = registry.all().single()
        assertTrue(online.contains(guest.username))
        assertNotNull(registry.guestForDevice(InetAddress.getLoopbackAddress()))
        assertEquals(Duration.ofMinutes(60), guest.limits.duration)

        get(location) // reload
        assertEquals(1, registry.all().size)
        assertEquals(1, sales.redeems)
    }

    @Test
    fun `another device cannot open someone else's purchase page`() {
        val r = post("/buy", "plan=p1&phone=0712345678")
        val location = Regex("Location: (\\S+)").find(r)!!.groupValues[1]
        sales.status = SaleStatus.PAID
        assertTrue(get(location, from = "127.0.0.2").startsWith("HTTP/1.1 404"))
        assertTrue(registry.all().isEmpty())
    }

    @Test
    fun `cancelled payment gives no access`() {
        val r = post("/buy", "plan=p1&phone=0712345678")
        val location = Regex("Location: (\\S+)").find(r)!!.groupValues[1]
        sales.status = SaleStatus.CANCELLED
        assertTrue(get(location).contains("No money was taken"))
        assertTrue(registry.all().isEmpty())
        assertEquals(0, sales.redeems)
    }

    @Test
    fun `payment errors are shown escaped`() {
        val page = post("/buy", "plan=p1&phone=bad")
        assertTrue(page.contains("&lt;like this&gt;"))
    }

    @Test
    fun `a guest code signs the device in`() {
        val c = registry.add("Family", GuestLimits())
        assertTrue(post("/login", "username=${c.username}&password=wrong").startsWith("HTTP/1.1 403"))
        assertEquals(null, registry.guestForDevice(InetAddress.getLoopbackAddress()))
        assertTrue(post("/login", "username=${c.username}&password=${c.password}").contains("This device is signed in"))
        assertEquals(c.username, registry.guestForDevice(InetAddress.getLoopbackAddress())?.username)
    }

    @Test
    fun `oversized forms are refused`() {
        assertTrue(post("/buy", "phone=" + "1".repeat(5000)).startsWith("HTTP/1.1 400"))
        assertTrue(sales.started.isEmpty())
    }
}
