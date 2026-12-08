package wifi.sharemy.server

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Base64

/** Result of asking Safaricom to show a payment prompt on the guest's phone. */
sealed class StkPushResult {
    data class Accepted(val checkoutRequestId: String) : StkPushResult()
    data class Rejected(val message: String) : StkPushResult()
}

/** Safaricom's answer to "what happened to this payment prompt?". */
enum class StkStatus { PAID, CANCELLED, FAILED, PENDING }

/**
 * A way to send a guest an M-Pesa PIN prompt and later confirm the payment. Implemented by
 * [DarajaClient] (Safaricom directly) and [PaystackClient]. Faked in tests.
 */
interface PaymentProvider {
    /** @param reference our purchase id, unique per purchase. */
    fun stkPush(reference: String, phone: String, amountKes: Int, description: String): StkPushResult

    /** Asks the provider, never the guest or host, what happened. Must only say PAID for the full amount. */
    fun query(checkoutRequestId: String, expectedAmountKes: Int): StkStatus
}

data class DarajaConfig(
    val baseUrl: String,
    val consumerKey: String,
    val consumerSecret: String,
    /** Paybill number, or the store number for a Till. */
    val shortCode: String,
    val passkey: String,
    /** CustomerPayBillOnline for a Paybill, CustomerBuyGoodsOnline for a Till. */
    val transactionType: String,
    /** For a Till: the till number that receives the money. For a Paybill: the same as shortCode. */
    val partyB: String,
    val callbackUrl: String,
)

/**
 * Daraja (Safaricom M-Pesa API) client: OAuth, STK Push (Lipa na M-Pesa Online) and STK Push Query.
 * Uses the JDK HTTP client so the server has no extra HTTP dependency.
 */
class DarajaClient(
    private val config: DarajaConfig,
    private val clock: Clock = Clock.systemUTC(),
    private val http: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build(),
) : PaymentProvider {
    private var token: String? = null
    private var tokenExpires: Instant = Instant.EPOCH

    @Synchronized
    private fun accessToken(): String {
        val now = clock.instant()
        token?.let { if (now.isBefore(tokenExpires)) return it }
        val basic = Base64.getEncoder().encodeToString("${config.consumerKey}:${config.consumerSecret}".toByteArray())
        val request = HttpRequest.newBuilder(URI("${config.baseUrl}/oauth/v1/generate?grant_type=client_credentials"))
            .header("Authorization", "Basic $basic")
            .timeout(Duration.ofSeconds(15))
            .GET().build()
        val body = send(request)
        val fresh = body["access_token"]?.jsonPrimitive?.content ?: error("Daraja OAuth failed")
        val expiresIn = body["expires_in"]?.jsonPrimitive?.content?.toLongOrNull() ?: 3599
        token = fresh
        tokenExpires = now.plusSeconds(expiresIn - 60)
        return fresh
    }

    private fun timestampAndPassword(): Pair<String, String> {
        val timestamp = TIMESTAMP.format(clock.instant().atZone(NAIROBI))
        val password = Base64.getEncoder().encodeToString((config.shortCode + config.passkey + timestamp).toByteArray())
        return timestamp to password
    }

    override fun stkPush(reference: String, phone: String, amountKes: Int, description: String): StkPushResult {
        val accountReference = "SMW" + reference.takeLast(8)
        val (timestamp, password) = timestampAndPassword()
        val payload = buildJsonObject {
            put("BusinessShortCode", config.shortCode)
            put("Password", password)
            put("Timestamp", timestamp)
            put("TransactionType", config.transactionType)
            put("Amount", amountKes)
            put("PartyA", phone)
            put("PartyB", config.partyB)
            put("PhoneNumber", phone)
            put("CallBackURL", config.callbackUrl)
            put("AccountReference", accountReference.take(12))
            put("TransactionDesc", description.take(13))
        }
        val body = try {
            post("/mpesa/stkpush/v1/processrequest", payload)
        } catch (e: Exception) {
            return StkPushResult.Rejected("M-Pesa is not reachable right now")
        }
        val code = body["ResponseCode"]?.jsonPrimitive?.content
        val checkout = body["CheckoutRequestID"]?.jsonPrimitive?.content
        return if (code == "0" && checkout != null) {
            StkPushResult.Accepted(checkout)
        } else {
            StkPushResult.Rejected(body["errorMessage"]?.jsonPrimitive?.content ?: "M-Pesa declined the request")
        }
    }

    // STK Query does not return the amount; Daraja only ever charges the amount we sent in stkPush.
    override fun query(checkoutRequestId: String, expectedAmountKes: Int): StkStatus {
        val (timestamp, password) = timestampAndPassword()
        val payload = buildJsonObject {
            put("BusinessShortCode", config.shortCode)
            put("Password", password)
            put("Timestamp", timestamp)
            put("CheckoutRequestID", checkoutRequestId)
        }
        val body = try {
            post("/mpesa/stkpushquery/v1/query", payload)
        } catch (e: Exception) {
            return StkStatus.PENDING
        }
        return statusFromResultCode(body["ResultCode"]?.jsonPrimitive?.content)
    }

    private fun post(path: String, payload: JsonObject): JsonObject {
        val request = HttpRequest.newBuilder(URI(config.baseUrl + path))
            .header("Authorization", "Bearer ${accessToken()}")
            .header("Content-Type", "application/json")
            .timeout(Duration.ofSeconds(30))
            .POST(HttpRequest.BodyPublishers.ofString(payload.toString()))
            .build()
        return send(request)
    }

    private fun send(request: HttpRequest): JsonObject {
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        return Json.parseToJsonElement(response.body()) as JsonObject
    }

    companion object {
        private val NAIROBI: ZoneId = ZoneId.of("Africa/Nairobi")
        private val TIMESTAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMddHHmmss")

        /**
         * Maps an STK result code. "0" is the only success. Anything we don't recognise while the
         * request may still be running (no code yet) stays PENDING; known failures end the purchase.
         */
        fun statusFromResultCode(code: String?): StkStatus = when (code) {
            null -> StkStatus.PENDING
            "0" -> StkStatus.PAID
            "1032" -> StkStatus.CANCELLED // cancelled by the user
            else -> StkStatus.FAILED // 1 insufficient funds, 1037 timeout, 2001 wrong PIN, ...
        }
    }
}
