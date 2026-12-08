package wifi.sharemy.server

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ApiTest {
    private val secret = "test-callback-secret-0123456789"
    private val mpesa = FakeMpesa()
    private val clock = MutableClock(java.time.Instant.ofEpochSecond(1_800_000_000))
    private val paystack = PaystackConfig(secretKey = "sk_test_x", webhookSigningSecret = "whsec_test", customerEmailDomain = "example.test")

    private fun sign(t: Long, body: String): String {
        val mac = javax.crypto.Mac.getInstance("HmacSHA512")
        mac.init(javax.crypto.spec.SecretKeySpec("whsec_test".toByteArray(), "HmacSHA512"))
        return "t=$t,v1=whk_1:" + mac.doFinal("$t.$body".toByteArray()).joinToString("") { "%02x".format(it) }
    }

    private fun api(block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        application { module(Payments(Store("jdbc:sqlite::memory:"), mpesa, clock), secret, paystack, clock) }
        block()
    }

    private fun field(json: String, name: String) = Json.parseToJsonElement(json).jsonObject[name]!!.jsonPrimitive.content

    @Test
    fun `full purchase flow over HTTP`() = api {
        val reg = client.post("/v1/hosts") {
            contentType(ContentType.Application.Json); setBody("""{"phone":"0712345678","displayName":"Njeri"}""")
        }
        assertEquals(HttpStatusCode.Created, reg.status)
        val token = field(reg.bodyAsText(), "token")
        val auth = "Bearer $token"

        val plan = client.post("/v1/plans") {
            header("Authorization", auth); contentType(ContentType.Application.Json)
            setBody("""{"name":"1 hour","priceKes":20,"durationMinutes":60}""")
        }
        assertEquals(HttpStatusCode.Created, plan.status)
        val planId = field(plan.bodyAsText(), "id")

        val purchase = client.post("/v1/purchases") {
            header("Authorization", auth); contentType(ContentType.Application.Json)
            setBody("""{"planId":"$planId","guestPhone":"0722000111","amountKes":1}""")
        }
        assertEquals(HttpStatusCode.Created, purchase.status)
        assertEquals("20", field(purchase.bodyAsText(), "amountKes"), "client cannot set the amount")
        val purchaseId = field(purchase.bodyAsText(), "id")

        // Callback with the wrong secret is ignored.
        val checkout = mpesa.pushes.single().third
        mpesa.statuses[checkout] = StkStatus.PAID
        val body = """{"Body":{"stkCallback":{"MerchantRequestID":"1","CheckoutRequestID":"$checkout","ResultCode":0,"ResultDesc":"ok",
            "CallbackMetadata":{"Item":[{"Name":"Amount","Value":20},{"Name":"MpesaReceiptNumber","Value":"QWE1234567"}]}}}}"""
        assertEquals(HttpStatusCode.NotFound, client.post("/v1/mpesa/callback/wrong-secret-wrong-secret") { setBody(body) }.status)
        assertEquals("PENDING", field(client.get("/v1/purchases/$purchaseId") { header("Authorization", auth) }.bodyAsText(), "status"))

        val cb = client.post("/v1/mpesa/callback/$secret") { setBody(body) }
        assertEquals(HttpStatusCode.OK, cb.status)
        assertEquals("PAID", field(client.get("/v1/purchases/$purchaseId") { header("Authorization", auth) }.bodyAsText(), "status"))

        val redeem = client.post("/v1/purchases/$purchaseId/redeem") { header("Authorization", auth) }
        assertEquals("60", field(redeem.bodyAsText(), "durationMinutes"))
        assertEquals(HttpStatusCode.Conflict, client.post("/v1/purchases/$purchaseId/redeem") { header("Authorization", auth) }.status)
    }

    @Test
    fun `Paystack webhook needs a valid fresh signature, and payment is still re-verified`() = api {
        val token = field(client.post("/v1/hosts") {
            contentType(ContentType.Application.Json); setBody("""{"phone":"0712345678","displayName":"Njeri"}""")
        }.bodyAsText(), "token")
        val planId = field(client.post("/v1/plans") {
            header("Authorization", "Bearer $token"); contentType(ContentType.Application.Json)
            setBody("""{"name":"1 hour","priceKes":20,"durationMinutes":60}""")
        }.bodyAsText(), "id")
        val purchaseId = field(client.post("/v1/purchases") {
            header("Authorization", "Bearer $token"); contentType(ContentType.Application.Json)
            setBody("""{"planId":"$planId","guestPhone":"0722000111"}""")
        }.bodyAsText(), "id")
        val ref = mpesa.pushes.single().third
        val body = """{"event":"charge.success","data":{"reference":"$ref","status":"success","amount":2000}}"""
        val now = clock.now.epochSecond
        suspend fun status() = field(client.get("/v1/purchases/$purchaseId") { header("Authorization", "Bearer $token") }.bodyAsText(), "status")

        // Unsigned, wrongly signed and stale webhooks are refused.
        assertEquals(HttpStatusCode.Unauthorized, client.post("/v1/paystack/webhook") { setBody(body) }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.post("/v1/paystack/webhook") { header("Paystack-Signature", sign(now, body + " ")); setBody(body) }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.post("/v1/paystack/webhook") { header("Paystack-Signature", sign(now - 600, body)); setBody(body) }.status)

        // A correctly signed webhook still isn't trusted until Verify Transaction agrees.
        assertEquals(HttpStatusCode.OK, client.post("/v1/paystack/webhook") { header("Paystack-Signature", sign(now, body)); setBody(body) }.status)
        assertEquals("PENDING", status())
        mpesa.statuses[ref] = StkStatus.PAID
        assertEquals(HttpStatusCode.OK, client.post("/v1/paystack/webhook") { header("Paystack-Signature", sign(now, body)); setBody(body) }.status)
        assertEquals("PAID", status())
    }

    @Test
    fun `requests without a valid token are refused`() = api {
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/plans").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/plans") { header("Authorization", "Bearer nope") }.status)
    }

    @Test
    fun `malformed callbacks are acknowledged and ignored`() = api {
        val r = client.post("/v1/mpesa/callback/$secret") { setBody("not json") }
        assertEquals(HttpStatusCode.OK, r.status)
        assertTrue(r.bodyAsText().contains("Accepted"))
    }
}
