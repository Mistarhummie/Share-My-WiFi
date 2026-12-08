package wifi.sharemy.gateway

import java.net.InetAddress
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GuestRegistryTest {
    private val clock = MutableClock()
    private val registry = GuestRegistry(clock)

    @Test
    fun `each guest gets unique random credentials`() {
        val a = registry.add("Amina", GuestLimits())
        val b = registry.add("Brian", GuestLimits())
        assertNotEquals(a.username, b.username)
        assertNotEquals(a.password, b.password)
        assertEquals(16, a.password.length)
        assertNotNull(registry.authenticate(a.username, a.password))
        assertNull(registry.authenticate(a.username, b.password))
        assertNull(registry.authenticate("nobody", a.password))
    }

    @Test
    fun `time limit ends access`() {
        val c = registry.add("Amina", GuestLimits(duration = Duration.ofMinutes(30)))
        clock.advance(Duration.ofMinutes(29))
        assertNotNull(registry.authenticate(c.username, c.password))
        clock.advance(Duration.ofMinutes(1))
        assertNull(registry.authenticate(c.username, c.password))
        assertEquals(DenialReason.TIME_LIMIT, registry.find(c.username)!!.denialReason(clock.now))
    }

    @Test
    fun `data limit ends access`() {
        val c = registry.add("Amina", GuestLimits(dataBytes = 1000))
        val guest = registry.find(c.username)!!
        guest.addUsage(999)
        assertNotNull(registry.authenticate(c.username, c.password))
        guest.addUsage(1)
        assertNull(registry.authenticate(c.username, c.password))
    }

    @Test
    fun `revoked guests are refused`() {
        val c = registry.add("Amina", GuestLimits())
        registry.revoke(c.username)
        assertNull(registry.authenticate(c.username, c.password))
    }

    @Test
    fun `throttle locks out repeated failures from one address`() {
        val throttle = AuthThrottle({ clock.now }, maxFailures = 3)
        val attacker = InetAddress.getByName("192.168.49.20")
        val other = InetAddress.getByName("192.168.49.21")
        repeat(3) { throttle.failure(attacker) }
        assertTrue(throttle.isLocked(attacker))
        assertTrue(!throttle.isLocked(other))
        clock.advance(Duration.ofMinutes(6))
        assertTrue(!throttle.isLocked(attacker))
    }
}
