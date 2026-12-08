package wifi.sharemy.host

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.os.BatteryManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import wifi.sharemy.gateway.AddressPolicy
import wifi.sharemy.gateway.Connector
import wifi.sharemy.gateway.Gateway
import wifi.sharemy.gateway.GuestRegistry
import wifi.sharemy.gateway.HttpProxyServer
import wifi.sharemy.gateway.PortalServer
import wifi.sharemy.gateway.Resolver
import wifi.sharemy.gateway.Socks5Server
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.security.SecureRandom

/** What the UI shows. Only the service changes it. */
sealed class SharingStatus {
    data class Off(val reason: String? = null) : SharingStatus()
    object Starting : SharingStatus()
    data class On(
        val networkName: String,
        val passphrase: String,
        val address: String,
        val portalPort: Int,
        val httpPort: Int,
        val socksPort: Int,
    ) : SharingStatus() {
        val portalUrl get() = "http://$address:$portalPort"
        /** Standard Wi-Fi QR code: phone cameras offer to join the network. */
        val wifiQr get() = "WIFI:T:WPA;S:${qrEscape(networkName)};P:${qrEscape(passphrase)};;"
    }
}

private fun qrEscape(s: String) = s.replace("\\", "\\\\").replace(";", "\\;").replace(",", "\\,").replace(":", "\\:").replace("\"", "\\\"")

data class GuestRow(val username: String, val label: String, val bytesUsed: Long, val dataLimit: Long?, val expiresAtMillis: Long?, val active: Boolean)

object Sharing {
    val status = MutableStateFlow<SharingStatus>(SharingStatus.Off())
    val guests = MutableStateFlow<List<GuestRow>>(emptyList())

    /** Set while sharing is on. The UI uses it to add and remove guests. */
    @Volatile var registry: GuestRegistry? = null
        internal set

    val statusFlow: StateFlow<SharingStatus> get() = status
}

/**
 * Runs the share: a Wi-Fi Direct group with a fresh random password, and the guarded gateway's
 * three listeners (payment portal, HTTP proxy, SOCKS5), all bound to the group address only.
 *
 * Stops by itself when the battery gets low, when the session's total data cap is reached, or when
 * the phone loses its own internet for long. The host can stop it at any time from the app or the
 * notification.
 */
class SharingService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs
    private var p2p: WifiP2pManager? = null
    private var channel: WifiP2pManager.Channel? = null
    private var gateway: Gateway? = null
    private val servers = mutableListOf<AutoCloseable>()
    private var log: ConnectionLogFile? = null
    private var stopping = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            shutdown(null)
            return START_NOT_STICKY
        }
        if (Sharing.status.value is SharingStatus.Off) {
            goForeground("Starting…")
            Sharing.status.value = SharingStatus.Starting
            startGroup()
        }
        return START_NOT_STICKY
    }

    @SuppressLint("MissingPermission") // Checked by MainActivity before starting the service.
    private fun startGroup() {
        val manager = getSystemService(WifiP2pManager::class.java) ?: return shutdown("This phone does not support Wi-Fi Direct")
        val ch = manager.initialize(this, mainLooper, null) ?: return shutdown("Wi-Fi Direct is not available")
        p2p = manager
        channel = ch

        val networkName = "DIRECT-SM-" + randomString(ALNUM, 6)
        val passphrase = randomString(ALNUM, 16)
        val config = WifiP2pConfig.Builder()
            .setNetworkName(networkName)
            .setPassphrase(passphrase)
            .enablePersistentMode(false) // a new name and password every time
            .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_AUTO)
            .build()

        // Clear any group left over from a previous session, then create ours.
        manager.removeGroup(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() = create()
            override fun onFailure(reason: Int) = create()
            fun create() = manager.createGroup(ch, config, object : WifiP2pManager.ActionListener {
                override fun onSuccess() = awaitGroup(networkName, passphrase, attempts = 0)
                override fun onFailure(reason: Int) = shutdown(p2pError(reason))
            })
        })
    }

    @SuppressLint("MissingPermission")
    private fun awaitGroup(networkName: String, passphrase: String, attempts: Int) {
        val manager = p2p ?: return
        manager.requestGroupInfo(channel) { group: WifiP2pGroup? ->
            val address = group?.`interface`?.let(::ipv4Of)
            when {
                address != null -> startGateway(networkName, passphrase, address)
                attempts < 20 -> handler.postDelayed({ awaitGroup(networkName, passphrase, attempts + 1) }, 500)
                else -> shutdown("The Wi-Fi group did not start. Turn Wi-Fi on and try again")
            }
        }
    }

    private fun startGateway(networkName: String, passphrase: String, address: InetAddress) {
        Thread({
            try {
                val connectivity = getSystemService(ConnectivityManager::class.java)
                fun uplink(): Network = connectivity.activeNetwork ?: throw IOException("This phone has no internet")
                val registry = GuestRegistry()
                val logFile = ConnectionLogFile(filesDir).also { log = it }
                val gw = Gateway(
                    registry = registry,
                    // Also block every address this phone itself has, including public IPv6 ones.
                    policy = AddressPolicy(extraBlocked = ownAddresses()),
                    resolver = Resolver { host -> uplink().getAllByName(host).toList() },
                    // Dial through the phone's real internet connection, never through the guest group.
                    connector = Connector { target, timeout -> uplink().socketFactory.createSocket().apply { connect(target, timeout) } },
                    log = logFile,
                )
                gateway = gw
                val api = HostApi(BuildConfig.API_BASE_URL) { prefs.token }
                servers += PortalServer(gw, address, PORTAL_PORT, BackendSales(api) { prefs.hostName }, httpProxyPort = HTTP_PORT).start()
                servers += HttpProxyServer(gw, address, HTTP_PORT).start()
                servers += Socks5Server(gw, address, SOCKS_PORT).start()
                Sharing.registry = registry
                val on = SharingStatus.On(networkName, passphrase, address.hostAddress!!, PORTAL_PORT, HTTP_PORT, SOCKS_PORT)
                handler.post {
                    Sharing.status.value = on
                    goForeground("Sharing as $networkName")
                    handler.postDelayed(::watch, WATCH_MS)
                }
            } catch (e: Exception) {
                handler.post { shutdown("Could not start sharing: ${e.message}") }
            }
        }, "start-gateway").start()
    }

    /** Runs every few seconds while sharing: refreshes the guest list and enforces the host's limits. */
    private fun watch() {
        if (stopping || Sharing.status.value !is SharingStatus.On) return
        val registry = Sharing.registry ?: return
        val now = registry.now()
        val rows = registry.all().map {
            GuestRow(it.username, it.label, it.bytesUsed, it.limits.dataBytes, it.expiresAt?.toEpochMilli(), it.denialReason(now) == null)
        }
        Sharing.guests.value = rows

        val totalMb = rows.sumOf { it.bytesUsed } / (1024 * 1024)
        prefs.sessionCapMb?.let { cap -> if (totalMb >= cap) return shutdown("Stopped: guests used your $cap MB limit") }

        val battery = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val plugged = (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        if (level >= 0 && !plugged && level * 100 / scale <= prefs.batteryCutoffPercent) {
            return shutdown("Stopped: battery below ${prefs.batteryCutoffPercent}%")
        }
        handler.postDelayed(::watch, WATCH_MS)
    }

    private fun shutdown(reason: String?) {
        if (stopping) return
        stopping = true
        handler.removeCallbacksAndMessages(null)
        Sharing.registry?.revokeAll()
        Sharing.registry = null
        servers.forEach { runCatching { it.close() } }
        servers.clear()
        gateway?.close()
        gateway = null
        log?.close()
        val ch = channel
        if (ch != null) p2p?.removeGroup(ch, null)
        Sharing.guests.value = emptyList()
        Sharing.status.value = SharingStatus.Off(reason)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        shutdown(null)
        super.onDestroy()
    }

    private fun goForeground(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Sharing", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, SharingService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Share My WiFi is on")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop sharing", stop).build())
            .build()
        startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
    }

    private fun ipv4Of(interfaceName: String): InetAddress? =
        runCatching { NetworkInterface.getByName(interfaceName)?.inetAddresses?.toList()?.firstOrNull { it is Inet4Address } }.getOrNull()

    private fun ownAddresses(): List<InetAddress> =
        runCatching { NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() } }.getOrDefault(emptyList())

    private fun p2pError(reason: Int) = when (reason) {
        WifiP2pManager.P2P_UNSUPPORTED -> "This phone does not support Wi-Fi Direct"
        WifiP2pManager.BUSY -> "Wi-Fi is busy. Turn Wi-Fi off and on, then try again"
        else -> "Could not start the Wi-Fi group. Make sure Wi-Fi is on"
    }

    companion object {
        const val ACTION_STOP = "wifi.sharemy.host.STOP"
        const val PORTAL_PORT = 8000
        const val HTTP_PORT = 8080
        const val SOCKS_PORT = 1080
        private const val CHANNEL = "sharing"
        private const val NOTIFICATION_ID = 1
        private const val WATCH_MS = 3_000L
        private const val ALNUM = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghjkmnpqrstuvwxyz23456789"
        private val random = SecureRandom()

        private fun randomString(alphabet: String, length: Int) = String(CharArray(length) { alphabet[random.nextInt(alphabet.length)] })

        fun start(context: Context) = context.startForegroundService(Intent(context, SharingService::class.java))

        fun stop(context: Context) = context.startService(Intent(context, SharingService::class.java).setAction(ACTION_STOP))
    }
}
