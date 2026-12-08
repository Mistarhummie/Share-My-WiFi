package wifi.sharemy.gateway

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.net.URI
import java.util.Base64

/**
 * HTTP proxy front end for guests without our app (iPhone, laptops): they enter the host's address
 * and port in their Wi-Fi proxy settings and sign in with their guest username and password.
 *
 * Supports CONNECT (all HTTPS traffic) and plain-HTTP requests in absolute form. Every request needs
 * Proxy-Authorization: Basic, unless the guest's device was signed in after paying on the portal
 * (see [GuestRegistry.bindDevice]). Each proxy connection carries one upstream connection; plain-HTTP
 * requests are forced to "Connection: close" so a guest cannot switch destinations mid-connection.
 */
class HttpProxyServer(
    gateway: Gateway,
    bindAddress: InetAddress,
    port: Int = 0,
) : GuestServer(gateway, bindAddress, port) {

    override fun handle(client: Socket) {
        val input = client.getInputStream()
        val output = client.getOutputStream()
        val head = readHead(input) ?: return respond(output, 400, "Bad Request")
        val lines = head.split("\r\n")
        val parts = lines.first().split(" ")
        if (parts.size != 3 || !parts[2].startsWith("HTTP/1.")) return respond(output, 400, "Bad Request")
        val (method, target, version) = parts
        val headers = lines.drop(1).filter { it.isNotEmpty() }.mapNotNull { line ->
            val i = line.indexOf(':')
            if (i <= 0) null else line.substring(0, i).trim() to line.substring(i + 1).trim()
        }

        val creds = credentials(headers)
        val guest = (if (creds != null) gateway.authenticate(client.inetAddress, creds.first, creds.second) else gateway.registry.guestForDevice(client.inetAddress))
            ?: return respond(output, 407, "Proxy Authentication Required", "Proxy-Authenticate: Basic realm=\"Share My WiFi\"\r\n")

        if (method.equals("CONNECT", ignoreCase = true)) {
            val (host, port) = splitAuthority(target, defaultPort = -1) ?: return respond(output, 400, "Bad Request")
            when (val opened = gateway.open(guest, host, port)) {
                is Gateway.Opened.Denied -> respondDenied(output, opened.reason)
                is Gateway.Opened.Ok -> {
                    output.write("$version 200 Connection Established\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    output.flush()
                    gateway.relay(guest, client, opened.upstream, host, port)
                }
            }
            return
        }

        val uri = try {
            URI(target)
        } catch (e: Exception) {
            return respond(output, 400, "Bad Request")
        }
        if (!"http".equals(uri.scheme, ignoreCase = true) || uri.rawAuthority == null) return respond(output, 400, "Bad Request")
        val (host, port) = splitAuthority(uri.rawAuthority.substringAfterLast('@'), defaultPort = 80)
            ?: return respond(output, 400, "Bad Request")
        val path = (uri.rawPath?.ifEmpty { "/" } ?: "/") + (uri.rawQuery?.let { "?$it" } ?: "")

        when (val opened = gateway.open(guest, host, port)) {
            is Gateway.Opened.Denied -> respondDenied(output, opened.reason)
            is Gateway.Opened.Ok -> {
                val forwarded = StringBuilder()
                forwarded.append("$method $path $version\r\n")
                for ((name, value) in headers) {
                    if (name.lowercase() in HOP_BY_HOP) continue
                    forwarded.append("$name: $value\r\n")
                }
                forwarded.append("Connection: close\r\n\r\n")
                opened.upstream.getOutputStream().apply {
                    write(forwarded.toString().toByteArray(Charsets.ISO_8859_1))
                    flush()
                }
                gateway.relay(guest, client, opened.upstream, host, port)
            }
        }
    }

    private fun credentials(headers: List<Pair<String, String>>): Pair<String, String>? {
        val value = headers.firstOrNull { it.first.equals("Proxy-Authorization", ignoreCase = true) }?.second ?: return null
        if (!value.startsWith("Basic ", ignoreCase = true)) return null
        val decoded = try {
            String(Base64.getDecoder().decode(value.substring(6).trim()), Charsets.UTF_8)
        } catch (e: IllegalArgumentException) {
            return null
        }
        val i = decoded.indexOf(':')
        return if (i < 0) null else decoded.substring(0, i) to decoded.substring(i + 1)
    }

    private fun respondDenied(output: OutputStream, reason: DenialReason) = when (reason) {
        DenialReason.UNRESOLVABLE, DenialReason.UPSTREAM_FAILED -> respond(output, 502, "Bad Gateway")
        DenialReason.TIME_LIMIT, DenialReason.DATA_LIMIT, DenialReason.REVOKED -> respond(output, 403, "Your Share My WiFi time or data has run out")
        else -> respond(output, 403, "Forbidden")
    }

    private fun respond(output: OutputStream, code: Int, reason: String, extraHeaders: String = "") {
        val body = "$code $reason\n"
        val response = "HTTP/1.1 $code $reason\r\n$extraHeaders" +
            "Content-Type: text/plain; charset=utf-8\r\nContent-Length: ${body.toByteArray().size}\r\nConnection: close\r\n\r\n$body"
        try {
            output.write(response.toByteArray(Charsets.UTF_8))
            output.flush()
        } catch (e: IOException) {
            // Client went away.
        }
    }

    internal companion object {
        private const val MAX_HEAD = 16 * 1024
        private val HOP_BY_HOP = setOf(
            "proxy-authorization", "proxy-connection", "connection", "keep-alive", "te", "trailer", "upgrade", "proxy-authenticate",
        )

        /** Reads up to the blank line ending the headers, one byte at a time so no body bytes are consumed. */
        fun readHead(input: InputStream): String? {
            val buf = StringBuilder()
            while (buf.length < MAX_HEAD) {
                val b = input.read()
                if (b < 0) return null
                buf.append(b.toChar())
                if (buf.endsWith("\r\n\r\n")) return buf.substring(0, buf.length - 4)
            }
            return null
        }

        /** Splits "host:port", "[v6]:port" or (with a default) a bare host. */
        fun splitAuthority(authority: String, defaultPort: Int): Pair<String, Int>? {
            val host: String
            val portText: String?
            if (authority.startsWith("[")) {
                val end = authority.indexOf(']')
                if (end < 0) return null
                host = authority.substring(1, end)
                portText = authority.substring(end + 1).removePrefix(":").ifEmpty { null }
            } else {
                val i = authority.lastIndexOf(':')
                if (i >= 0 && authority.indexOf(':') != i) return null // bare IPv6 must be bracketed
                host = if (i >= 0) authority.substring(0, i) else authority
                portText = if (i >= 0) authority.substring(i + 1) else null
            }
            val port = portText?.toIntOrNull() ?: defaultPort
            if (host.isEmpty() || port !in 1..65535) return null
            return host to port
        }
    }
}
