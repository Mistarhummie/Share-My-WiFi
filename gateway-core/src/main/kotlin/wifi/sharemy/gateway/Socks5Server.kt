package wifi.sharemy.gateway

import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket

/**
 * SOCKS5 front end (RFC 1928) with mandatory username/password authentication (RFC 1929).
 * Only CONNECT is supported: no BIND (would open listening ports on the host) and no UDP ASSOCIATE.
 * The Android guest app tunnels all traffic through this.
 */
class Socks5Server(
    gateway: Gateway,
    bindAddress: InetAddress,
    port: Int = 0,
) : GuestServer(gateway, bindAddress, port) {

    override fun handle(client: Socket) {
        val input = DataInputStream(client.getInputStream())
        val output = client.getOutputStream()

        // Greeting: VER, NMETHODS, METHODS...
        if (input.readUnsignedByte() != 5) return
        val methods = ByteArray(input.readUnsignedByte()).also(input::readFully)
        val signedInDevice = gateway.registry.guestForDevice(client.inetAddress)
        val guest: Guest
        if (methods.any { it == METHOD_USERPASS }) {
            output.write(byteArrayOf(5, METHOD_USERPASS))
            // RFC 1929: VER(1), ULEN, UNAME, PLEN, PASSWD
            if (input.readUnsignedByte() != 1) return
            val username = String(ByteArray(input.readUnsignedByte()).also(input::readFully), Charsets.UTF_8)
            val password = String(ByteArray(input.readUnsignedByte()).also(input::readFully), Charsets.UTF_8)
            guest = gateway.authenticate(client.inetAddress, username, password) ?: run {
                output.write(byteArrayOf(1, 1))
                return
            }
            output.write(byteArrayOf(1, 0))
        } else if (signedInDevice != null && methods.any { it == METHOD_NO_AUTH }) {
            output.write(byteArrayOf(5, METHOD_NO_AUTH))
            guest = signedInDevice
        } else {
            output.write(byteArrayOf(5, METHOD_NONE_ACCEPTABLE))
            return
        }

        // Request: VER, CMD, RSV, ATYP, DST.ADDR, DST.PORT
        if (input.readUnsignedByte() != 5) return
        val cmd = input.readUnsignedByte()
        input.readUnsignedByte()
        val host = when (input.readUnsignedByte()) {
            ATYP_IPV4 -> InetAddress.getByAddress(ByteArray(4).also(input::readFully)).hostAddress
            ATYP_IPV6 -> InetAddress.getByAddress(ByteArray(16).also(input::readFully)).hostAddress
            ATYP_DOMAIN -> String(ByteArray(input.readUnsignedByte()).also(input::readFully), Charsets.US_ASCII)
            else -> {
                reply(output, REP_ADDRESS_TYPE_NOT_SUPPORTED)
                return
            }
        }
        val port = input.readUnsignedShort()
        if (cmd != CMD_CONNECT) {
            reply(output, REP_COMMAND_NOT_SUPPORTED)
            return
        }

        when (val opened = gateway.open(guest, host, port)) {
            is Gateway.Opened.Denied -> reply(output, replyFor(opened.reason))
            is Gateway.Opened.Ok -> {
                // Report 0.0.0.0:0 as the bound address: guests have no need to learn the host's uplink address.
                reply(output, REP_SUCCEEDED)
                gateway.relay(guest, client, opened.upstream, host, port)
            }
        }
    }

    private fun reply(output: OutputStream, code: Byte) {
        try {
            output.write(byteArrayOf(5, code, 0, ATYP_IPV4.toByte(), 0, 0, 0, 0, 0, 0))
            output.flush()
        } catch (e: IOException) {
            // Client went away.
        }
    }

    private fun replyFor(reason: DenialReason): Byte = when (reason) {
        DenialReason.BLOCKED_DESTINATION -> REP_NOT_ALLOWED
        DenialReason.UNRESOLVABLE -> REP_HOST_UNREACHABLE
        DenialReason.UPSTREAM_FAILED -> REP_CONNECTION_REFUSED
        else -> REP_NOT_ALLOWED
    }

    private companion object {
        const val METHOD_NO_AUTH: Byte = 0x00
        const val METHOD_USERPASS: Byte = 0x02
        const val METHOD_NONE_ACCEPTABLE: Byte = 0xFF.toByte()
        const val CMD_CONNECT = 1
        const val ATYP_IPV4 = 1
        const val ATYP_DOMAIN = 3
        const val ATYP_IPV6 = 4
        const val REP_SUCCEEDED: Byte = 0
        const val REP_NOT_ALLOWED: Byte = 2
        const val REP_HOST_UNREACHABLE: Byte = 4
        const val REP_CONNECTION_REFUSED: Byte = 5
        const val REP_COMMAND_NOT_SUPPORTED: Byte = 7
        const val REP_ADDRESS_TYPE_NOT_SUPPORTED: Byte = 8
    }
}
