package wifi.sharemy.gateway

import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore

/**
 * Accept loop shared by everything guests can talk to: the proxies and the payment portal.
 *
 * It binds to one address only: the host's address on the private Wi-Fi group. Binding to the
 * wildcard address would also expose the proxy on the home Wi-Fi or mobile network, so it is
 * refused outright.
 */
abstract class GuestServer(
    protected val gateway: Gateway,
    private val bindAddress: InetAddress,
    private val port: Int,
    private val maxClients: Int = 256,
    private val handshakeTimeoutMillis: Int = 10_000,
) : Closeable {
    private var server: ServerSocket? = null
    private val pool: ExecutorService = Executors.newCachedThreadPool { r ->
        Thread(r, "${javaClass.simpleName}-client").apply { isDaemon = true }
    }
    private val slots = Semaphore(maxClients)

    init {
        require(!bindAddress.isAnyLocalAddress) { "Refusing to listen on every interface; bind to the guest network address" }
    }

    val localPort: Int get() = server?.localPort ?: error("Not started")

    fun start(): GuestServer {
        val s = ServerSocket()
        s.reuseAddress = true
        s.bind(InetSocketAddress(bindAddress, port), 128)
        server = s
        Thread({ acceptLoop(s) }, "${javaClass.simpleName}-accept").apply { isDaemon = true }.start()
        return this
    }

    private fun acceptLoop(s: ServerSocket) {
        while (!s.isClosed) {
            val client = try {
                s.accept()
            } catch (e: SocketException) {
                return
            } catch (e: IOException) {
                continue
            }
            if (!slots.tryAcquire()) {
                closeQuietly(client)
                continue
            }
            pool.execute {
                try {
                    client.soTimeout = handshakeTimeoutMillis
                    client.tcpNoDelay = true
                    handle(client)
                } catch (e: IOException) {
                    // Malformed or abandoned handshake.
                } finally {
                    closeQuietly(client)
                    slots.release()
                }
            }
        }
    }

    /** Parse the protocol, authenticate, call [Gateway.open] then [Gateway.relay]. */
    protected abstract fun handle(client: Socket)

    override fun close() {
        closeQuietly(server)
        pool.shutdownNow()
    }
}
