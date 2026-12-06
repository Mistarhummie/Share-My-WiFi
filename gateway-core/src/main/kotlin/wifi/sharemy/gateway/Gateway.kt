package wifi.sharemy.gateway

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Turns a hostname into addresses. On Android, use the uplink Network's resolver. */
fun interface Resolver {
    fun resolve(host: String): List<InetAddress>
}

/** Opens an outbound TCP connection. On Android, use the uplink Network's socket factory. */
fun interface Connector {
    fun connect(address: InetSocketAddress, timeoutMillis: Int): Socket
}

/** Metadata about one guest connection. Never contains content, only who, where, when and how much. */
data class ConnectionRecord(
    val username: String,
    val host: String,
    val port: Int,
    val startedAt: Instant,
    val endedAt: Instant?,
    val bytesUp: Long,
    val bytesDown: Long,
    val denied: DenialReason?,
)

fun interface ConnectionLog {
    fun record(entry: ConnectionRecord)
}

/**
 * The guarded gateway shared by the SOCKS5 and HTTP front ends. It is the only place guest traffic
 * leaves the phone, so every rule lives here: authentication, limits, the destination policy and
 * accounting. Front ends only parse their protocol and then call [open] and [relay].
 */
class Gateway(
    val registry: GuestRegistry,
    private val policy: AddressPolicy = AddressPolicy(),
    private val resolver: Resolver = Resolver { InetAddress.getAllByName(it).toList() },
    private val connector: Connector = Connector { addr, timeout -> Socket().apply { connect(addr, timeout) } },
    private val log: ConnectionLog = ConnectionLog { },
    private val connectTimeout: Duration = Duration.ofSeconds(10),
    private val idleTimeout: Duration = Duration.ofMinutes(5),
    sweepInterval: Duration = Duration.ofSeconds(2),
) : Closeable {
    sealed class Opened {
        class Ok(val upstream: Socket, val address: InetSocketAddress) : Opened()
        class Denied(val reason: DenialReason) : Opened()
    }

    private val active = ConcurrentHashMap<String, MutableSet<Closeable>>()
    private val sweeper: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "gateway-sweeper").apply { isDaemon = true }
    }
    val authThrottle = AuthThrottle(registry::now)

    init {
        registry.onRevoked { closeAll(it.username) }
        val ms = sweepInterval.toMillis()
        sweeper.scheduleWithFixedDelay(::sweep, ms, ms, TimeUnit.MILLISECONDS)
    }

    /** Checks credentials, with brute-force throttling per client address. */
    fun authenticate(client: InetAddress, username: String, password: String): Guest? {
        if (authThrottle.isLocked(client)) return null
        val guest = registry.authenticate(username, password)
        if (guest == null) authThrottle.failure(client) else authThrottle.success(client)
        return guest
    }

    /**
     * Resolves [host] (a name or an IP literal) and connects to the first address the policy allows.
     * Names are resolved here, on the host, and the resulting address is what gets checked and
     * dialled, which defeats DNS-rebinding tricks that point a public name at a home address.
     */
    fun open(guest: Guest, host: String, port: Int): Opened {
        val started = registry.now()
        fun deny(reason: DenialReason): Opened {
            log.record(ConnectionRecord(guest.username, host, port, started, started, 0, 0, reason))
            return Opened.Denied(reason)
        }
        guest.denialReason(started)?.let { return deny(it) }
        if ((active[guest.username]?.size ?: 0) >= guest.limits.maxConnections) return deny(DenialReason.TOO_MANY_CONNECTIONS)
        if (!policy.isAllowedPort(port)) return deny(DenialReason.BLOCKED_DESTINATION)

        val literal = parseLiteralOrNull(host.removePrefix("[").removeSuffix("]"))
        val candidates = if (literal != null) {
            listOf(InetAddress.getByAddress(literal))
        } else {
            if (!isPlausibleHostname(host)) return deny(DenialReason.UNRESOLVABLE)
            try {
                resolver.resolve(host)
            } catch (e: IOException) {
                return deny(DenialReason.UNRESOLVABLE)
            }
        }
        if (candidates.isEmpty()) return deny(DenialReason.UNRESOLVABLE)
        val allowed = candidates.filter(policy::isAllowedAddress)
        if (allowed.isEmpty()) return deny(DenialReason.BLOCKED_DESTINATION)

        for (address in allowed) {
            val target = InetSocketAddress(address, port)
            try {
                // The connector must dial exactly this checked address, never re-resolve the name.
                val socket = connector.connect(target, connectTimeout.toMillis().toInt())
                return Opened.Ok(socket, target)
            } catch (e: IOException) {
                // Try the next allowed address.
            }
        }
        return deny(DenialReason.UPSTREAM_FAILED)
    }

    /**
     * Copies bytes both ways until either side closes or the guest runs out of time or data. Blocks
     * until the connection ends. Usage is counted in both directions against the guest's data limit;
     * the limit can be overshot by at most one buffer (16 KB) per open connection.
     */
    fun relay(guest: Guest, client: Socket, upstream: Socket, host: String, port: Int) {
        val started = registry.now()
        val up = AtomicLong()
        val down = AtomicLong()
        val pair = Closeable {
            closeQuietly(client)
            closeQuietly(upstream)
        }
        track(guest.username, pair)
        try {
            val idleMs = idleTimeout.toMillis().toInt()
            client.soTimeout = idleMs
            upstream.soTimeout = idleMs
            val upThread = Thread({ pump(guest, client.getInputStream(), upstream.getOutputStream(), up, pair) }, "relay-up")
            upThread.isDaemon = true
            upThread.start()
            pump(guest, upstream.getInputStream(), client.getOutputStream(), down, pair)
            upThread.join()
        } finally {
            untrack(guest.username, pair)
            pair.close()
            log.record(ConnectionRecord(guest.username, host, port, started, registry.now(), up.get(), down.get(), null))
        }
    }

    private fun pump(guest: Guest, from: InputStream, to: OutputStream, counter: AtomicLong, pair: Closeable) {
        val buffer = ByteArray(16 * 1024)
        try {
            while (true) {
                if (guest.denialReason(registry.now()) != null) break
                val n = from.read(buffer)
                if (n < 0) break
                guest.addUsage(n.toLong())
                counter.addAndGet(n.toLong())
                to.write(buffer, 0, n)
                to.flush()
            }
        } catch (e: IOException) {
            // Closed by the other direction, a timeout or the peer. Either way, this connection is over.
        } finally {
            pair.close()
        }
    }

    fun activeConnections(username: String): Int = active[username]?.size ?: 0

    private fun track(username: String, c: Closeable) {
        active.computeIfAbsent(username) { ConcurrentHashMap.newKeySet() }.add(c)
    }

    private fun untrack(username: String, c: Closeable) {
        active[username]?.remove(c)
    }

    private fun closeAll(username: String) {
        active[username]?.toList()?.forEach(::closeQuietly)
    }

    /** Closes connections of guests whose time ran out while they were idle. */
    private fun sweep() {
        val now = registry.now()
        for (username in active.keys) {
            val guest = registry.find(username) ?: continue
            if (guest.denialReason(now) != null) closeAll(username)
        }
    }

    override fun close() {
        sweeper.shutdownNow()
        active.keys.forEach(::closeAll)
    }

    private companion object {
        val HOSTNAME = Regex("^(?=.{1,253}$)([a-zA-Z0-9_]([a-zA-Z0-9_-]{0,61}[a-zA-Z0-9])?)(\\.[a-zA-Z0-9_]([a-zA-Z0-9_-]{0,61}[a-zA-Z0-9])?)*\\.?$")

        fun isPlausibleHostname(host: String) = HOSTNAME.matches(host)
    }
}

internal fun closeQuietly(c: Closeable?) {
    try {
        c?.close()
    } catch (e: IOException) {
        // Nothing useful to do.
    }
}
