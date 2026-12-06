package wifi.sharemy.gateway

import java.net.InetAddress
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * Locks out a client address after repeated wrong passwords. Guest passwords are long and random,
 * so guessing is already hopeless; this mainly stops a guest from burning the host's battery and
 * CPU with password attempts.
 */
class AuthThrottle(
    private val now: () -> Instant,
    private val maxFailures: Int = 5,
    private val window: Duration = Duration.ofMinutes(1),
    private val lockout: Duration = Duration.ofMinutes(5),
) {
    private class State(var windowStart: Instant, var failures: Int, var lockedUntil: Instant?)

    private val states = ConcurrentHashMap<InetAddress, State>()

    fun isLocked(client: InetAddress): Boolean {
        val until = states[client]?.lockedUntil ?: return false
        return now().isBefore(until)
    }

    fun failure(client: InetAddress) {
        val t = now()
        states.compute(client) { _, s ->
            val state = if (s == null || Duration.between(s.windowStart, t) > window) State(t, 0, s?.lockedUntil) else s
            state.failures++
            if (state.failures >= maxFailures) {
                state.lockedUntil = t.plus(lockout)
                state.failures = 0
                state.windowStart = t
            }
            state
        }
    }

    fun success(client: InetAddress) {
        states.remove(client)
    }
}
