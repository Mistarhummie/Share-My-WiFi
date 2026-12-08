package wifi.sharemy.gateway

import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

class MutableClock(var now: Instant = Instant.parse("2026-12-06T12:00:00Z")) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId?): Clock = this
    override fun instant(): Instant = now
    fun advance(d: Duration) {
        now = now.plus(d)
    }
}

/** A loopback TCP server that echoes bytes back, standing in for a website. */
class EchoServer : Closeable {
    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    val port: Int get() = server.localPort

    init {
        Thread {
            while (!server.isClosed) {
                val s = try { server.accept() } catch (e: Exception) { return@Thread }
                Thread {
                    s.use { sock ->
                        val buf = ByteArray(8192)
                        val input = sock.getInputStream()
                        val out = sock.getOutputStream()
                        try {
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                out.flush()
                            }
                        } catch (e: Exception) { }
                    }
                }.apply { isDaemon = true }.start()
            }
        }.apply { isDaemon = true }.start()
    }

    override fun close() = server.close()
}

/**
 * A fake internet. Names resolve to the given addresses, and connections to [publicAddress] are
 * secretly routed to a loopback server, so the gateway's policy sees a public address. Every address
 * actually dialled is recorded.
 */
class FakeNet(
    private val loopbackPort: Int,
    val names: Map<String, List<String>> = mapOf(
        "example.test" to listOf(PUBLIC),
        "rebind.test" to listOf("192.168.1.1"),
        "mixed.test" to listOf("10.0.0.1", PUBLIC),
    ),
) {
    val dialled = mutableListOf<InetSocketAddress>()

    val resolver = Resolver { host ->
        names[host]?.map { InetAddress.getByName(it) } ?: throw java.net.UnknownHostException(host)
    }

    val connector = Connector { addr, timeout ->
        synchronized(dialled) { dialled += addr }
        check(addr.address.hostAddress == PUBLIC) { "Test tried to dial ${addr.address}" }
        Socket().apply { connect(InetSocketAddress(InetAddress.getLoopbackAddress(), loopbackPort), timeout) }
    }

    companion object {
        const val PUBLIC = "8.8.4.4"
    }
}
