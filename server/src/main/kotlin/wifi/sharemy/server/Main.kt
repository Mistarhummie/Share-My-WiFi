package wifi.sharemy.server

import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.receive
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import java.security.MessageDigest
import java.time.Clock

@Serializable data class RegisterHostRequest(val phone: String, val displayName: String)
@Serializable data class RegisterHostResponse(val hostId: String, val token: String)
@Serializable data class PlanRequest(val name: String, val priceKes: Int, val durationMinutes: Int? = null, val dataMb: Int? = null)
@Serializable data class PlanDto(val id: String, val name: String, val priceKes: Int, val durationMinutes: Int?, val dataMb: Int?, val active: Boolean)
@Serializable data class PlanActiveRequest(val active: Boolean)
@Serializable data class PurchaseRequest(val planId: String, val guestPhone: String)
@Serializable data class PurchaseDto(val id: String, val planId: String, val amountKes: Int, val status: String, val redeemed: Boolean)
@Serializable data class EarningsDto(val paidPurchases: Int, val grossKes: Long, val platformFeeKes: Long, val hostShareKes: Long)
@Serializable data class ErrorDto(val error: String)

private fun Plan.dto() = PlanDto(id, name, priceKes, durationMinutes, dataMb, active)
private fun Purchase.dto() = PurchaseDto(id, planId, amountKes, status.name, redeemedAt != null)

private val log = LoggerFactory.getLogger("sharemywifi")

/**
 * HTTP API used by the host app.
 *
 * @param callbackSecret (Daraja only) random string that forms part of the M-Pesa callback URL. It keeps
 *   casual forgers away, but the real protection is that callbacks are always confirmed by STK Query.
 * @param paystack (Paystack only) used to check webhook signatures.
 */
fun Application.module(payments: Payments, callbackSecret: String? = null, paystack: PaystackConfig? = null, clock: Clock = Clock.systemUTC()) {
    require(callbackSecret == null || callbackSecret.length >= 24) { "Callback secret must be at least 24 characters" }

    install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
    install(StatusPages) {
        exception<ApiError> { call, e -> call.respond(HttpStatusCode.fromValue(e.status), ErrorDto(e.message)) }
        exception<SerializationException> { call, _ -> call.respond(HttpStatusCode.BadRequest, ErrorDto("Invalid request")) }
        exception<io.ktor.server.plugins.BadRequestException> { call, _ -> call.respond(HttpStatusCode.BadRequest, ErrorDto("Invalid request")) }
        exception<Throwable> { call, e ->
            log.error("Unhandled error", e)
            call.respond(HttpStatusCode.InternalServerError, ErrorDto("Something went wrong"))
        }
    }

    fun ApplicationCall.host() = payments.authenticate(request.headers["Authorization"])

    routing {
        get("/health") { call.respond(mapOf("ok" to true)) }

        post("/v1/hosts") {
            val r = call.receive<RegisterHostRequest>()
            val created = payments.registerHost(r.phone, r.displayName)
            call.respond(HttpStatusCode.Created, RegisterHostResponse(created.host.id, created.token))
        }

        get("/v1/plans") { call.respond(payments.plans(call.host()).map { it.dto() }) }

        post("/v1/plans") {
            val host = call.host()
            val r = call.receive<PlanRequest>()
            call.respond(HttpStatusCode.Created, payments.createPlan(host, r.name, r.priceKes, r.durationMinutes, r.dataMb).dto())
        }

        post("/v1/plans/{id}/active") {
            val host = call.host()
            payments.setPlanActive(host, call.parameters["id"]!!, call.receive<PlanActiveRequest>().active)
            call.respond(HttpStatusCode.NoContent)
        }

        post("/v1/purchases") {
            val host = call.host()
            val r = call.receive<PurchaseRequest>()
            call.respond(HttpStatusCode.Created, payments.startPurchase(host, r.planId, r.guestPhone).dto())
        }

        get("/v1/purchases/{id}") {
            call.respond(payments.purchase(call.host(), call.parameters["id"]!!).dto())
        }

        post("/v1/purchases/{id}/redeem") {
            call.respond(payments.redeem(call.host(), call.parameters["id"]!!).dto())
        }

        get("/v1/earnings") {
            val e = payments.earnings(call.host())
            call.respond(EarningsDto(e.paidPurchases, e.grossKes, e.platformFeeKes, e.hostShareKes))
        }

        post("/v1/paystack/webhook") {
            val raw = call.receiveText()
            val config = paystack
            if (config == null || !PaystackClient.verifyWebhook(
                    config, raw, call.request.headers["Paystack-Signature"], call.request.headers["X-Paystack-Signature"], clock,
                )
            ) {
                call.respond(HttpStatusCode.Unauthorized)
                return@post
            }
            try {
                val data = Json.parseToJsonElement(raw).jsonObject["data"]?.jsonObject
                // Whatever the event says, the purchase is re-checked with Verify Transaction.
                payments.onCallback(data?.get("reference")?.jsonPrimitive?.content, null)
            } catch (e: Exception) {
                log.warn("Ignoring malformed Paystack webhook: ${e.javaClass.simpleName}")
            }
            call.respond(HttpStatusCode.OK)
        }

        post("/v1/mpesa/callback/{secret}") {
            val given = call.parameters["secret"].orEmpty()
            if (callbackSecret == null || !MessageDigest.isEqual(given.toByteArray(), callbackSecret.toByteArray())) {
                call.respond(HttpStatusCode.NotFound)
                return@post
            }
            try {
                val stk = Json.parseToJsonElement(call.receiveText()).jsonObject["Body"]?.jsonObject?.get("stkCallback")?.jsonObject
                val checkout = stk?.get("CheckoutRequestID")?.jsonPrimitive?.content
                val receipt = (stk?.get("CallbackMetadata") as? JsonObject)?.get("Item")?.let { it as? JsonArray }
                    ?.map { it.jsonObject }
                    ?.firstOrNull { it["Name"]?.jsonPrimitive?.content == "MpesaReceiptNumber" }
                    ?.get("Value")?.jsonPrimitive?.content
                payments.onCallback(checkout, receipt)
            } catch (e: Exception) {
                log.warn("Ignoring malformed M-Pesa callback: ${e.javaClass.simpleName}")
            }
            // Always acknowledge, or Safaricom keeps retrying.
            call.respond(buildJsonObject { put("ResultCode", 0); put("ResultDesc", "Accepted") })
        }
    }
}

fun main() {
    fun env(name: String) = System.getenv(name) ?: error("Missing environment variable $name")
    val store = Store(System.getenv("DATABASE_URL") ?: "jdbc:sqlite:sharemywifi.db")
    val fee = (System.getenv("PLATFORM_FEE_PERCENT") ?: "10").toInt()
    val port = (System.getenv("PORT") ?: "8080").toInt()

    when (val provider = System.getenv("PAYMENT_PROVIDER") ?: "paystack") {
        "paystack" -> {
            val config = PaystackConfig(
                secretKey = env("PAYSTACK_SECRET_KEY"),
                webhookSigningSecret = System.getenv("PAYSTACK_WEBHOOK_SECRET"),
                customerEmailDomain = env("PAYSTACK_CUSTOMER_EMAIL_DOMAIN"),
            )
            val payments = Payments(store, PaystackClient(config), platformFeePercent = fee)
            embeddedServer(Netty, port = port) { module(payments, paystack = config) }.start(wait = true)
        }
        "daraja" -> {
            val callbackSecret = env("CALLBACK_SECRET")
            val config = DarajaConfig(
                baseUrl = System.getenv("DARAJA_BASE_URL") ?: "https://sandbox.safaricom.co.ke",
                consumerKey = env("DARAJA_CONSUMER_KEY"),
                consumerSecret = env("DARAJA_CONSUMER_SECRET"),
                shortCode = env("DARAJA_SHORTCODE"),
                passkey = env("DARAJA_PASSKEY"),
                transactionType = System.getenv("DARAJA_TRANSACTION_TYPE") ?: "CustomerPayBillOnline",
                partyB = System.getenv("DARAJA_PARTY_B") ?: env("DARAJA_SHORTCODE"),
                callbackUrl = env("PUBLIC_BASE_URL").trimEnd('/') + "/v1/mpesa/callback/" + callbackSecret,
            )
            val payments = Payments(store, DarajaClient(config), platformFeePercent = fee)
            embeddedServer(Netty, port = port) { module(payments, callbackSecret = callbackSecret) }.start(wait = true)
        }
        else -> error("PAYMENT_PROVIDER must be paystack or daraja, not $provider")
    }
}
