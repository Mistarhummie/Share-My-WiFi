package wifi.sharemy.gateway

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/**
 * Decides which destinations a guest may reach.
 *
 * The rule is simple: guests get the public internet and nothing else. Any address that could
 * belong to the host phone, the home network, the ISP's carrier-grade NAT, or a special-purpose
 * range is refused. IPv6 forms that embed an IPv4 address (mapped, NAT64, 6to4, compatible) are
 * unwrapped and the embedded IPv4 address is checked too, so they cannot be used to sneak past
 * the IPv4 rules.
 *
 * @param extraBlocked addresses to refuse in addition to the built-in ranges, typically every
 *   address assigned to the host's own interfaces (including its public IPv6 addresses).
 */
class AddressPolicy(
    extraBlocked: Collection<InetAddress> = emptyList(),
    private val blockedPorts: Set<Int> = DEFAULT_BLOCKED_PORTS,
) {
    private val extra: Set<String> = extraBlocked.map { it.hostAddress }.toSet()

    fun isAllowedPort(port: Int): Boolean = port in 1..65535 && port !in blockedPorts

    fun isAllowedAddress(address: InetAddress): Boolean {
        if (address.hostAddress in extra) return false
        val bytes = address.address
        return when (address) {
            is Inet4Address -> !matchesAny(bytes, BLOCKED_V4)
            is Inet6Address -> isAllowedV6(bytes)
            else -> false
        }
    }

    private fun isAllowedV6(bytes: ByteArray): Boolean {
        if (matchesAny(bytes, BLOCKED_V6)) return false
        embeddedV4(bytes)?.let { v4 -> if (matchesAny(v4, BLOCKED_V4)) return false }
        return true
    }

    /** Returns an IPv4 address embedded in an IPv6 address by a translation scheme, if any. */
    private fun embeddedV4(b: ByteArray): ByteArray? = when {
        // ::ffff:a.b.c.d (IPv4-mapped) and ::a.b.c.d (deprecated IPv4-compatible)
        (0..9).all { b[it] == 0.toByte() } &&
            ((b[10] == 0xff.toByte() && b[11] == 0xff.toByte()) || (b[10] == 0.toByte() && b[11] == 0.toByte())) ->
            b.copyOfRange(12, 16)
        // 64:ff9b::a.b.c.d (NAT64 well-known prefix)
        CIDR_NAT64.matches(b) -> b.copyOfRange(12, 16)
        // 2002:AABB:CCDD::/48 (6to4)
        CIDR_6TO4.matches(b) -> b.copyOfRange(2, 6)
        else -> null
    }

    companion object {
        /** SMTP (spam), NetBIOS/SMB (worms) and the null port. */
        val DEFAULT_BLOCKED_PORTS: Set<Int> = setOf(0, 25, 135, 137, 138, 139, 445)

        private val BLOCKED_V4 = listOf(
            "0.0.0.0/8",        // "this network"
            "10.0.0.0/8",       // private
            "100.64.0.0/10",    // carrier-grade NAT (ISP internal)
            "127.0.0.0/8",      // loopback: the host phone itself
            "169.254.0.0/16",   // link-local
            "172.16.0.0/12",    // private
            "192.0.0.0/24",     // IETF protocol assignments
            "192.0.2.0/24",     // documentation
            "192.88.99.0/24",   // 6to4 relay anycast
            "192.168.0.0/16",   // private: home routers, Wi-Fi Direct groups
            "198.18.0.0/15",    // benchmarking
            "198.51.100.0/24",  // documentation
            "203.0.113.0/24",   // documentation
            "224.0.0.0/4",      // multicast
            "240.0.0.0/4",      // reserved, includes broadcast
        ).map(Cidr::parse)

        private val BLOCKED_V6 = listOf(
            "::/128",           // unspecified
            "::1/128",          // loopback
            "100::/64",         // discard-only
            "2001:db8::/32",    // documentation
            "2001::/32",        // Teredo (can tunnel to arbitrary IPv4)
            "fc00::/7",         // unique local (home networks)
            "fe80::/10",        // link-local
            "fec0::/10",        // deprecated site-local
            "ff00::/8",         // multicast
        ).map(Cidr::parse)

        private val CIDR_NAT64 = Cidr.parse("64:ff9b::/96")
        private val CIDR_6TO4 = Cidr.parse("2002::/16")

        private fun matchesAny(bytes: ByteArray, cidrs: List<Cidr>) = cidrs.any { it.matches(bytes) }
    }
}

/** An address range such as 192.168.0.0/16. Literal addresses only; never triggers DNS. */
internal class Cidr(private val network: ByteArray, private val prefix: Int) {
    fun matches(address: ByteArray): Boolean {
        if (address.size != network.size) return false
        var bits = prefix
        var i = 0
        while (bits > 0) {
            val mask = if (bits >= 8) 0xff else (0xff shl (8 - bits)) and 0xff
            if ((address[i].toInt() and mask) != (network[i].toInt() and mask)) return false
            bits -= 8
            i++
        }
        return true
    }

    companion object {
        fun parse(text: String): Cidr {
            val (addr, len) = text.split("/")
            return Cidr(parseLiteral(addr), len.toInt())
        }
    }
}

/**
 * Parses an IP literal without any DNS lookup. [parseLiteralOrNull] returns null for anything that
 * is not a literal. InetAddress.getByName would fall back to DNS for hostnames, which we must never do implicitly.
 */
internal fun parseLiteral(text: String): ByteArray {
    return parseLiteralOrNull(text) ?: throw IllegalArgumentException("Not an IP literal: $text")
}

internal fun parseLiteralOrNull(text: String): ByteArray? {
    if (text.isEmpty()) return null
    val looksV4 = text.all { it.isDigit() || it == '.' }
    val looksV6 = text.contains(':') &&
        text.all { it == ':' || it == '.' || it.isDigit() || it.lowercaseChar() in 'a'..'f' }
    if (!looksV4 && !looksV6) return null
    if (looksV4) {
        val parts = text.split(".")
        if (parts.size != 4) return null
        val out = ByteArray(4)
        for ((i, p) in parts.withIndex()) {
            if (p.isEmpty() || p.length > 3) return null
            val v = p.toInt()
            if (v > 255) return null
            out[i] = v.toByte()
        }
        return out
    }
    // Digits, hex letters, colons and dots only: getByName parses this as a literal, no DNS.
    return try {
        InetAddress.getByName(text).address
    } catch (e: Exception) {
        null
    }
}
