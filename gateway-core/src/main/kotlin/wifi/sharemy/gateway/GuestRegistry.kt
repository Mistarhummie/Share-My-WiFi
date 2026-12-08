package wifi.sharemy.gateway

import java.net.InetAddress
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/** Limits the host sets for one guest. A null limit means "no limit of that kind". */
data class GuestLimits(
    val dataBytes: Long? = null,
    val duration: Duration? = null,
    val maxConnections: Int = 64,
)

/** What the host hands to a guest, usually inside a QR code. Shown once, never stored in plain text. */
data class GuestCredentials(val username: String, val password: String)

class Guest internal constructor(
    val username: String,
    val label: String,
    val limits: GuestLimits,
    val createdAt: Instant,
    private val salt: ByteArray,
    private val passwordHash: ByteArray,
) {
    val expiresAt: Instant? = limits.duration?.let { createdAt.plus(it) }
    private val used = AtomicLong(0)

    @Volatile
    var revoked: Boolean = false
        internal set

    val bytesUsed: Long get() = used.get()

    internal fun addUsage(bytes: Long): Long = used.addAndGet(bytes)

    internal fun passwordMatches(candidate: String): Boolean =
        MessageDigest.isEqual(hash(candidate, salt), passwordHash)

    /** Why this guest may not use the connection right now, or null if they may. */
    fun denialReason(now: Instant): DenialReason? = when {
        revoked -> DenialReason.REVOKED
        expiresAt != null && !now.isBefore(expiresAt) -> DenialReason.TIME_LIMIT
        limits.dataBytes != null && used.get() >= limits.dataBytes -> DenialReason.DATA_LIMIT
        else -> null
    }

    internal companion object {
        private const val ITERATIONS = 10_000

        fun hash(password: String, salt: ByteArray): ByteArray {
            val spec = PBEKeySpec(password.toCharArray(), salt, ITERATIONS, 256)
            try {
                return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            } finally {
                spec.clearPassword()
            }
        }
    }
}

enum class DenialReason { BAD_CREDENTIALS, REVOKED, TIME_LIMIT, DATA_LIMIT, TOO_MANY_CONNECTIONS, BLOCKED_DESTINATION, UNRESOLVABLE, UPSTREAM_FAILED }

/**
 * Holds the guests the host has let in. Every guest gets their own random username and password,
 * so one guest's credentials can be revoked without affecting anyone else, and usage is counted
 * per guest.
 */
class GuestRegistry(
    private val clock: Clock = Clock.systemUTC(),
    private val random: SecureRandom = SecureRandom(),
) {
    private val guests = ConcurrentHashMap<String, Guest>()
    private val listeners = mutableListOf<(Guest) -> Unit>()
    private val devices = HashMap<InetAddress, String>()

    fun add(label: String, limits: GuestLimits): GuestCredentials {
        val username = "g" + randomString(USERNAME_ALPHABET, 7)
        val password = randomString(PASSWORD_ALPHABET, 16)
        val salt = ByteArray(16).also(random::nextBytes)
        val guest = Guest(username, label, limits, clock.instant(), salt, Guest.hash(password, salt))
        check(guests.putIfAbsent(username, guest) == null) { "Username collision" }
        return GuestCredentials(username, password)
    }

    /**
     * Checks a guest's username and password. Returns the guest only if the credentials match and
     * the guest still has time and data left. Unknown usernames take the same time as wrong
     * passwords, so a guest cannot probe which usernames exist.
     */
    fun authenticate(username: String, password: String): Guest? {
        val guest = guests[username]
        if (guest == null) {
            Guest.hash(password, DUMMY_SALT)
            return null
        }
        if (!guest.passwordMatches(password)) return null
        if (guest.denialReason(clock.instant()) != null) return null
        return guest
    }

    fun find(username: String): Guest? = guests[username]

    /**
     * Signs a guest's device in by its address on the guest network, so apps that cannot send proxy
     * passwords (most Android apps, some iPhone apps) still work. One device per guest: binding a new
     * device replaces the old one.
     *
     * Trade-off: another guest on the same Wi-Fi group who copies this address could ride on the
     * session. Guests using the guest app (password-based) are not exposed to this.
     */
    fun bindDevice(username: String, device: InetAddress) {
        val guest = guests[username] ?: throw IllegalArgumentException("Unknown guest")
        synchronized(devices) {
            devices.entries.removeIf { it.value == guest.username }
            devices[device] = guest.username
        }
    }

    /** The guest signed in on this device, if their access is still valid. */
    fun guestForDevice(device: InetAddress): Guest? {
        val username = synchronized(devices) { devices[device] } ?: return null
        val guest = guests[username] ?: return null
        return guest.takeIf { it.denialReason(clock.instant()) == null }
    }

    fun all(): List<Guest> = guests.values.sortedBy { it.createdAt }

    /** Cuts a guest off immediately, including their open connections. */
    fun revoke(username: String) {
        val guest = guests[username] ?: return
        guest.revoked = true
        synchronized(devices) { devices.entries.removeIf { it.value == username } }
        synchronized(listeners) { listeners.toList() }.forEach { it(guest) }
    }

    fun revokeAll() = guests.keys.forEach(::revoke)

    internal fun onRevoked(listener: (Guest) -> Unit) {
        synchronized(listeners) { listeners += listener }
    }

    fun now(): Instant = clock.instant()

    private fun randomString(alphabet: String, length: Int) =
        String(CharArray(length) { alphabet[random.nextInt(alphabet.length)] })

    private companion object {
        // No look-alike characters (0/O, 1/l/I) so guests can type credentials by hand if needed.
        const val USERNAME_ALPHABET = "abcdefghjkmnpqrstuvwxyz23456789"
        const val PASSWORD_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghjkmnpqrstuvwxyz23456789"
        val DUMMY_SALT = ByteArray(16)
    }
}
