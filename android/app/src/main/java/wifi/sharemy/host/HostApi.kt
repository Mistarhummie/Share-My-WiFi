package wifi.sharemy.host

import org.json.JSONArray
import org.json.JSONObject
import wifi.sharemy.gateway.PlanOffer
import wifi.sharemy.gateway.SaleException
import wifi.sharemy.gateway.SaleStatus
import wifi.sharemy.gateway.Sales
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

class ApiException(val status: Int, message: String) : IOException(message)

data class Earnings(val paidPurchases: Int, val grossKes: Long, val platformFeeKes: Long, val hostShareKes: Long)

/**
 * Client for the Share My WiFi payments server. HTTPS only (cleartext is disabled in the manifest).
 * Blocking calls: use from a background thread.
 */
class HostApi(private val baseUrl: String, private val token: () -> String?) {

    fun register(phone: String, displayName: String): String {
        val r = request("POST", "/v1/hosts", JSONObject().put("phone", phone).put("displayName", displayName), auth = false)
        return (r as JSONObject).getString("token")
    }

    fun plans(): List<PlanOffer> {
        val arr = request("GET", "/v1/plans") as JSONArray
        return (0 until arr.length()).map { arr.getJSONObject(it) }.filter { it.getBoolean("active") }.map(::offer)
    }

    fun createPlan(name: String, priceKes: Int, durationMinutes: Int?, dataMb: Int?): PlanOffer {
        val body = JSONObject().put("name", name).put("priceKes", priceKes)
        durationMinutes?.let { body.put("durationMinutes", it) }
        dataMb?.let { body.put("dataMb", it) }
        return offer(request("POST", "/v1/plans", body) as JSONObject)
    }

    fun archivePlan(id: String) {
        request("POST", "/v1/plans/${enc(id)}/active", JSONObject().put("active", false))
    }

    fun startPurchase(planId: String, guestPhone: String): String =
        (request("POST", "/v1/purchases", JSONObject().put("planId", planId).put("guestPhone", guestPhone)) as JSONObject).getString("id")

    fun purchaseStatus(id: String): SaleStatus =
        SaleStatus.valueOf((request("GET", "/v1/purchases/${enc(id)}") as JSONObject).getString("status"))

    fun redeem(id: String): PlanOffer = offer(request("POST", "/v1/purchases/${enc(id)}/redeem", null) as JSONObject)

    fun earnings(): Earnings {
        val o = request("GET", "/v1/earnings") as JSONObject
        return Earnings(o.getInt("paidPurchases"), o.getLong("grossKes"), o.getLong("platformFeeKes"), o.getLong("hostShareKes"))
    }

    private fun offer(o: JSONObject) = PlanOffer(
        id = o.getString("id"),
        name = o.getString("name"),
        priceKes = o.getInt("priceKes"),
        durationMinutes = if (o.isNull("durationMinutes")) null else o.getInt("durationMinutes"),
        dataMb = if (o.isNull("dataMb")) null else o.getInt("dataMb"),
    )

    private fun request(method: String, path: String, body: JSONObject? = null, auth: Boolean = true): Any? {
        val conn = URL(baseUrl.trimEnd('/') + path).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = 10_000
            conn.readTimeout = 30_000
            conn.setRequestProperty("Accept", "application/json")
            if (auth) {
                val t = token() ?: throw ApiException(401, "Not signed in")
                conn.setRequestProperty("Authorization", "Bearer $t")
            }
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toString().toByteArray()) }
            }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                val message = runCatching { JSONObject(text).getString("error") }.getOrNull() ?: "Server error ($code)"
                throw ApiException(code, message)
            }
            if (text.isBlank()) return null
            return if (text.trimStart().startsWith("[")) JSONArray(text) else JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
}

/** Connects the guest portal to the payments server. Plans are cached for a minute. */
class BackendSales(private val api: HostApi, private val name: () -> String) : Sales {
    @Volatile private var cached: List<PlanOffer> = emptyList()
    @Volatile private var cachedAt = 0L

    override fun hostName() = name()

    override fun offers(): List<PlanOffer> {
        val now = System.currentTimeMillis()
        if (now - cachedAt > 60_000) {
            cached = api.plans()
            cachedAt = now
        }
        return cached
    }

    override fun start(planId: String, guestPhone: String): String = try {
        api.startPurchase(planId, guestPhone)
    } catch (e: ApiException) {
        // Validation and rate-limit messages are written for guests; anything else stays generic.
        throw SaleException(if (e.status in 400..499 && e.status != 401) e.message ?: "Please try again" else "Payments are unavailable right now")
    }

    override fun status(purchaseId: String) = api.purchaseStatus(purchaseId)

    override fun redeem(purchaseId: String) = api.redeem(purchaseId)
}
