package wifi.sharemy.server

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

data class PaystackConfig(
    /** sk_test_... or sk_live_... Never ships in the app; server only. */
    val secretKey: String,
    /** whsec_... signing secret for the Paystack-Signature header. Optional: without it the legacy X-Paystack-Signature is checked. */
    val webhookSigningSecret: String? = null,
    /** Paystack needs a customer email; guests have none, so one is made up from the purchase id at this domain. */
    val customerEmailDomain: String,
    val baseUrl: String = "https://api.paystack.co",
)

/**
 * Paystack Kenya: M-Pesa STK Push through Paystack's Charge API, confirmed with Verify Transaction.
 * Settles to the business's bank account (for example NCBA).
 */
class PaystackClient(
    private val config: PaystackConfig,
    private val http: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build(),
) : PaymentProvider {

    override fun stkPush(reference: String, phone: String, amountKes: Int, description: String): StkPushResult {
        val payload = buildJsonObject {
            put("email", "guest-${reference.lowercase()}@${config.customerEmailDomain}")
            put("amount", amountKes * 100) // Paystack amounts are in cents
            put("currency", "KES")
            put("reference", reference)
            putJsonObject("mobile_money") {
                put("phone", "+$phone")
                put("provider", "mpesa")
            }
            putJsonObject("metadata") { put("description", description) }
        }
        val body = try {
            call(HttpRequest.newBuilder(URI("${config.baseUrl}/charge")).POST(HttpRequest.BodyPublishers.ofString(payload.toString())))
        } catch (e: Exception) {
            return StkPushResult.Rejected("M-Pesa is not reachable right now")
        }
        val ok = body["status"]?.jsonPrimitive?.content == "true"
        val data = body["data"] as? JsonObject
        val status = data?.get("status")?.jsonPrimitive?.content
        return if (ok && status != "failed") {
            StkPushResult.Accepted(data?.get("reference")?.jsonPrimitive?.content ?: reference)
        } else {
            StkPushResult.Rejected(data?.get("gateway_response")?.jsonPrimitive?.content ?: body["message"]?.jsonPrimitive?.content ?: "Payment could not be started")
        }
    }

    override fun query(checkoutRequestId: String, expectedAmountKes: Int): StkStatus {
        val ref = URLEncoder.encode(checkoutRequestId, Charsets.UTF_8)
        val body = try {
            call(HttpRequest.newBuilder(URI("${config.baseUrl}/transaction/verify/$ref")).GET())
        } catch (e: Exception) {
            return StkStatus.PENDING
        }
        val data = body["data"] as? JsonObject ?: return StkStatus.PENDING
        return statusFrom(
            status = data["status"]?.jsonPrimitive?.content,
            amountCents = data["amount"]?.jsonPrimitive?.content?.toLongOrNull(),
            currency = data["currency"]?.jsonPrimitive?.content,
            expectedAmountKes = expectedAmountKes,
        )
    }

    private fun call(builder: HttpRequest.Builder): JsonObject {
        val request = builder
            .header("Authorization", "Bearer ${config.secretKey}")
            .header("Content-Type", "application/json")
            .timeout(Duration.ofSeconds(30))
            .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        return Json.parseToJsonElement(response.body()).jsonObject
    }

    companion object {
        /** Only "success" for the exact amount in KES counts as paid. */
        fun statusFrom(status: String?, amountCents: Long?, currency: String?, expectedAmountKes: Int): StkStatus = when (status) {
            "success" ->
                if (amountCents == expectedAmountKes * 100L && (currency == null || currency == "KES")) StkStatus.PAID else StkStatus.FAILED
            "failed", "reversed" -> StkStatus.FAILED
            else -> StkStatus.PENDING // ongoing, pending, processing, queued, abandoned (prompt not answered yet)
        }

        /**
         * Checks a webhook's signature.
         *
         * Paystack-Signature: "t=<unix seconds>,v1=<key id>:<hex HMAC-SHA512 of t.body>" keyed with the
         * whsec_ secret; rejected if t is more than 5 minutes off. Without a signing secret, falls back to
         * the legacy X-Paystack-Signature: hex HMAC-SHA512 of the body keyed with the secret key.
         */
        fun verifyWebhook(config: PaystackConfig, rawBody: String, signatureHeader: String?, legacyHeader: String?, clock: Clock): Boolean {
            val signing = config.webhookSigningSecret
            if (signing != null) {
                val header = signatureHeader ?: return false
                val fields = header.split(',').map { it.trim().substringBefore('=') to it.trim().substringAfter('=', "") }
                val t = fields.firstOrNull { it.first == "t" }?.second?.toLongOrNull() ?: return false
                if (Math.abs(clock.instant().epochSecond - t) > 300) return false
                val expected = hmacHex(signing, "$t.$rawBody")
                return fields.filter { it.first == "v1" }.any { constantTimeEquals(it.second.substringAfter(':'), expected) }
            }
            val legacy = legacyHeader ?: return false
            return constantTimeEquals(legacy.lowercase(), hmacHex(config.secretKey, rawBody))
        }

        private fun hmacHex(key: String, message: String): String {
            val mac = Mac.getInstance("HmacSHA512")
            mac.init(SecretKeySpec(key.toByteArray(), "HmacSHA512"))
            return mac.doFinal(message.toByteArray()).joinToString("") { "%02x".format(it) }
        }

        private fun constantTimeEquals(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
    }
}
