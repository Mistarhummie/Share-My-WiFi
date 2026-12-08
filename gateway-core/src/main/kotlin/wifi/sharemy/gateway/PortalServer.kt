package wifi.sharemy.gateway

import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.net.URLDecoder
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/** A plan as guests see it on the portal. */
data class PlanOffer(val id: String, val name: String, val priceKes: Int, val durationMinutes: Int?, val dataMb: Int?) {
    fun limits() = GuestLimits(
        dataBytes = dataMb?.let { it.toLong() * 1024 * 1024 },
        duration = durationMinutes?.let { Duration.ofMinutes(it.toLong()) },
    )

    fun describe(): String = listOfNotNull(
        durationMinutes?.let { if (it % 60 == 0) "${it / 60} h" else "$it min" },
        dataMb?.let { if (it % 1024 == 0) "${it / 1024} GB" else "$it MB" },
    ).joinToString(" · ")
}

enum class SaleStatus { PENDING, PAID, CANCELLED, FAILED }

/**
 * What the portal needs from the payments server. The host app implements it with HTTP calls; the
 * portal never talks to M-Pesa directly and never decides by itself that someone has paid.
 */
interface Sales {
    fun hostName(): String
    fun offers(): List<PlanOffer>

    /** Starts an M-Pesa prompt. Returns the purchase id, or throws [SaleException] with a message for the guest. */
    fun start(planId: String, guestPhone: String): String
    fun status(purchaseId: String): SaleStatus

    /** Claims a paid purchase, once. Returns the plan it bought. */
    fun redeem(purchaseId: String): PlanOffer
}

class SaleException(message: String) : Exception(message)

/**
 * The page guests open after joining the Wi-Fi (http://192.168.49.1:8000). They pick a plan, enter
 * their M-Pesa number, approve the prompt on their phone, and once the payments server confirms the
 * payment, their device is signed in and they also get a username and password for other devices
 * or apps.
 *
 * Security notes:
 * - Bound to the guest network address only, like the proxies.
 * - No JavaScript, strict Content-Security-Policy, every value HTML-escaped.
 * - A purchase page can only be viewed from the device that started it.
 * - Each paid purchase creates exactly one guest, even if the page is reloaded.
 */
class PortalServer(
    gateway: Gateway,
    bindAddress: InetAddress,
    port: Int = 0,
    private val sales: Sales,
    private val proxyHost: String = bindAddress.hostAddress,
    private val httpProxyPort: Int = 8080,
) : GuestServer(gateway, bindAddress, port) {

    private class Pending(val device: InetAddress, @Volatile var credentials: GuestCredentials? = null, @Volatile var offer: PlanOffer? = null)

    private val pending = ConcurrentHashMap<String, Pending>()

    override fun handle(client: Socket) {
        val input = client.getInputStream()
        val output = client.getOutputStream()
        val head = HttpProxyServer.readHead(input) ?: return
        val lines = head.split("\r\n")
        val parts = lines.first().split(" ")
        if (parts.size != 3) return send(output, 400, page("Bad request", "<p>Something went wrong. Please try again.</p>"))
        val (method, path) = parts
        val headers = lines.drop(1).associate { l -> l.substringBefore(':').trim().lowercase() to l.substringAfter(':', "").trim() }

        try {
            when {
                method == "GET" && path == "/" -> send(output, 200, home())
                method == "POST" && (path == "/buy" || path == "/login") -> {
                    val length = headers["content-length"]?.toIntOrNull() ?: 0
                    if (length !in 1..MAX_FORM) return send(output, 400, page("Bad request", "<p>Please try again.</p>"))
                    val body = ByteArray(length)
                    var read = 0
                    while (read < length) {
                        val n = input.read(body, read, length - read)
                        if (n < 0) return
                        read += n
                    }
                    val form = parseForm(String(body, Charsets.UTF_8))
                    if (path == "/buy") buy(output, client.inetAddress, form) else login(output, client.inetAddress, form)
                }
                method == "GET" && path.startsWith("/wait/") -> wait(output, client.inetAddress, path.removePrefix("/wait/"))
                else -> send(output, 404, page("Not found", "<p><a href=\"/\">Back to the start</a></p>"))
            }
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            send(output, 502, page("Try again", "<p>We couldn't reach the payment service. Please try again in a moment.</p><p><a href=\"/\">Back</a></p>"))
        }
    }

    private fun home(): String {
        val offers = sales.offers()
        val signIn = """<h2>Have a username and password?</h2>
            <form method="post" action="/login"><label>Username<br><input name="username" autocomplete="username" maxlength="32" required></label>
            <label>Password<br><input name="password" type="password" autocomplete="current-password" maxlength="64" required></label>
            <button type="submit">Sign in</button></form>"""
        if (offers.isEmpty()) return page("Share My WiFi", "<p>${esc(sales.hostName())} has no plans on sale right now.</p>$signIn")
        val options = offers.joinToString("") { o ->
            """<label class="plan"><input type="radio" name="plan" value="${esc(o.id)}" required> <b>${esc(o.name)}</b> · KES ${o.priceKes}<br><small>${esc(o.describe())}</small></label>"""
        }
        return page(
            "Get online",
            """<p>Shared by <b>${esc(sales.hostName())}</b>. Pay with M-Pesa and you'll be online in a minute.</p>
            <form method="post" action="/buy">$options
            <label>M-Pesa number<br><input name="phone" inputmode="tel" autocomplete="tel" placeholder="0712 345 678" required maxlength="16"></label>
            <button type="submit">Pay with M-Pesa</button></form>
            <p><small>You will get an M-Pesa prompt on your phone. Never share your M-Pesa PIN with anyone.</small></p>$signIn""",
        )
    }

    /** Signs a device in with a username and password the host gave out (family, friends, vouchers). */
    private fun login(output: OutputStream, device: InetAddress, form: Map<String, String>) {
        val guest = gateway.authenticate(device, form["username"].orEmpty().trim(), form["password"].orEmpty().trim())
            ?: return send(output, 403, page("Couldn't sign in", "<p>Check the username and password, or ask the host for a new code.</p><p><a href=\"/\">Back</a></p>"))
        gateway.registry.bindDevice(guest.username, device)
        send(output, 200, page("You're online", "<p>This device is signed in.</p>" + proxySteps()))
    }

    private fun buy(output: OutputStream, device: InetAddress, form: Map<String, String>) {
        val planId = form["plan"].orEmpty()
        val phone = form["phone"].orEmpty()
        if (pending.values.count { it.device == device && it.credentials == null } >= 3) {
            return send(output, 429, page("Please wait", "<p>You already have payments waiting. Finish or cancel them on your phone first.</p>"))
        }
        val id = try {
            sales.start(planId, phone)
        } catch (e: SaleException) {
            return send(output, 400, page("Couldn't start payment", "<p>${esc(e.message ?: "Please try again.")}</p><p><a href=\"/\">Back</a></p>"))
        }
        require(ID.matches(id)) { "Unexpected purchase id" }
        pending[id] = Pending(device)
        redirect(output, "/wait/$id")
    }

    private fun wait(output: OutputStream, device: InetAddress, id: String) {
        val p = pending[id]?.takeIf { ID.matches(id) && it.device == device }
            ?: return send(output, 404, page("Not found", "<p><a href=\"/\">Back to the start</a></p>"))
        p.credentials?.let { return send(output, 200, online(p.offer!!, it)) }
        when (sales.status(id)) {
            SaleStatus.PENDING -> send(
                output, 200,
                page("Check your phone", "<p>Enter your M-Pesa PIN on your phone to pay. This page updates by itself.</p>"),
                refreshSeconds = 3,
            )
            SaleStatus.CANCELLED -> send(output, 200, page("Payment cancelled", "<p>No money was taken.</p><p><a href=\"/\">Try again</a></p>"))
            SaleStatus.FAILED -> send(output, 200, page("Payment didn't go through", "<p>No access was given. If money left your M-Pesa, keep the SMS and contact the host.</p><p><a href=\"/\">Try again</a></p>"))
            SaleStatus.PAID -> {
                val creds = synchronized(p) {
                    p.credentials ?: run {
                        val offer = sales.redeem(id)
                        val c = gateway.registry.add("M-Pesa ${id.takeLast(6)}", offer.limits())
                        gateway.registry.bindDevice(c.username, device)
                        p.offer = offer
                        p.credentials = c
                        c
                    }
                }
                send(output, 200, online(p.offer!!, creds))
            }
        }
    }

    private fun online(offer: PlanOffer, c: GuestCredentials) = page(
        "You're online",
        """<p>Paid for <b>${esc(offer.name)}</b> (${esc(offer.describe())}). This device is signed in.</p>
        ${proxySteps()}
        <h2>Using another app or device?</h2>
        <p>Sign in with:</p>
        <p class="box">Username: <b>${esc(c.username)}</b><br>Password: <b>${esc(c.password)}</b></p>
        <p><small>Keep these private. Anyone with them uses your time and data.</small></p>""",
    )

    private fun proxySteps() = """<h2>One more step on this device</h2>
        <p>Open Wi-Fi settings, tap this network, set <b>Proxy</b> to <b>Manual</b> and enter:</p>
        <p class="box">Host: <b>${esc(proxyHost)}</b><br>Port: <b>$httpProxyPort</b></p>"""

    private fun redirect(output: OutputStream, location: String) {
        write(output, "HTTP/1.1 303 See Other\r\nLocation: $location\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
    }

    private fun send(output: OutputStream, code: Int, html: String, refreshSeconds: Int? = null) {
        val body = html.toByteArray(Charsets.UTF_8)
        val head = buildString {
            append("HTTP/1.1 $code ${if (code == 200) "OK" else "Error"}\r\n")
            append("Content-Type: text/html; charset=utf-8\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline'; form-action 'self'; base-uri 'none'; frame-ancestors 'none'\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("Referrer-Policy: no-referrer\r\n")
            append("Cache-Control: no-store\r\n")
            refreshSeconds?.let { append("Refresh: $it\r\n") }
            append("Connection: close\r\n\r\n")
        }
        write(output, head.toByteArray(Charsets.US_ASCII) + body)
    }

    private fun write(output: OutputStream, bytes: ByteArray) {
        try {
            output.write(bytes)
            output.flush()
        } catch (e: IOException) {
            // Guest closed the page.
        }
    }

    internal companion object {
        const val MAX_FORM = 4096
        val ID = Regex("^[A-Za-z0-9_-]{4,64}$")

        fun esc(s: String): String = buildString(s.length) {
            for (ch in s) when (ch) {
                '<' -> append("&lt;"); '>' -> append("&gt;"); '&' -> append("&amp;")
                '"' -> append("&quot;"); '\'' -> append("&#39;")
                else -> append(ch)
            }
        }

        fun parseForm(body: String): Map<String, String> = body.split('&').mapNotNull { pair ->
            val i = pair.indexOf('=')
            if (i <= 0) return@mapNotNull null
            try {
                URLDecoder.decode(pair.substring(0, i), "UTF-8") to URLDecoder.decode(pair.substring(i + 1), "UTF-8")
            } catch (e: IllegalArgumentException) {
                null
            }
        }.toMap()

        fun page(title: String, content: String) = """<!doctype html><html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1"><title>${esc(title)}</title>
<style>body{font-family:system-ui,sans-serif;max-width:28rem;margin:2rem auto;padding:0 1rem;line-height:1.45;color:#1b1b1b}
h1{font-size:1.4rem}h2{font-size:1.05rem;margin-top:1.5rem}label{display:block;margin:.75rem 0}
.plan{border:1px solid #ccc;border-radius:.5rem;padding:.6rem}input[name=phone]{font-size:1.1rem;padding:.5rem;width:100%;box-sizing:border-box}
button{background:#1f8a3b;color:#fff;border:0;border-radius:.5rem;padding:.75rem 1rem;font-size:1.05rem;width:100%}
.box{background:#f2f5f2;border-radius:.5rem;padding:.75rem;font-family:ui-monospace,monospace}</style></head>
<body><h1>${esc(title)}</h1>$content</body></html>"""
    }
}
