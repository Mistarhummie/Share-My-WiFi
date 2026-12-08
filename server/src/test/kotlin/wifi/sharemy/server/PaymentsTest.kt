package wifi.sharemy.server

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class MutableClock(var now: Instant = Instant.parse("2026-12-08T09:00:00Z")) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId?) = this
    override fun instant() = now
    fun advance(d: Duration) { now = now.plus(d) }
}

/** Fake M-Pesa: records prompts; the test decides what Safaricom's query will say. */
class FakeMpesa : PaymentProvider {
    val pushes = mutableListOf<Triple<String, Int, String>>()
    val statuses = mutableMapOf<String, StkStatus>()
    var reject = false
    var queries = 0

    override fun stkPush(reference: String, phone: String, amountKes: Int, description: String): StkPushResult {
        if (reject) return StkPushResult.Rejected("declined")
        val id = "ws_CO_${pushes.size + 1}"
        pushes += Triple(phone, amountKes, id)
        statuses[id] = StkStatus.PENDING
        return StkPushResult.Accepted(id)
    }

    override fun query(checkoutRequestId: String, expectedAmountKes: Int): StkStatus {
        queries++
        return statuses[checkoutRequestId] ?: StkStatus.FAILED
    }
}

class PaymentsTest {
    val clock = MutableClock()
    val mpesa = FakeMpesa()
    val store = Store("jdbc:sqlite::memory:")
    val payments = Payments(store, mpesa, clock)
    val host = payments.registerHost("0712 345 678", "Mama Njeri").host
    val plan = payments.createPlan(host, "30 minutes", 10, 30, null)

    @Test
    fun `phone numbers are normalised for Daraja`() {
        assertEquals("254712345678", Payments.normalisePhone("0712345678"))
        assertEquals("254712345678", Payments.normalisePhone("+254 712 345 678"))
        assertEquals("254110345678", Payments.normalisePhone("0110-345-678"))
        assertNull(Payments.normalisePhone("0812345678"))
        assertNull(Payments.normalisePhone("071234567"))
        assertNull(Payments.normalisePhone("07123456789"))
        assertNull(Payments.normalisePhone("07a2345678"))
    }

    @Test
    fun `amount always comes from the plan`() {
        payments.startPurchase(host, plan.id, "0722000111")
        assertEquals(Triple("254722000111", 10, "ws_CO_1"), mpesa.pushes.single())
    }

    @Test
    fun `a forged callback does not mark a purchase paid`() {
        val p = payments.startPurchase(host, plan.id, "0722000111")
        // Attacker posts a "success" callback, but Safaricom's query still says pending.
        payments.onCallback(p.checkoutRequestId, "QWE1234567")
        assertEquals(PurchaseStatus.PENDING, store.purchase(p.id)!!.status)
        assertFailsWith<ApiError> { payments.redeem(host, p.id) }
    }

    @Test
    fun `a confirmed payment can be redeemed exactly once`() {
        val p = payments.startPurchase(host, plan.id, "0722000111")
        mpesa.statuses[p.checkoutRequestId!!] = StkStatus.PAID
        payments.onCallback(p.checkoutRequestId, "QWE1234567")
        val paid = store.purchase(p.id)!!
        assertEquals(PurchaseStatus.PAID, paid.status)
        assertEquals("QWE1234567", paid.mpesaReceipt)
        assertEquals(30, payments.redeem(host, p.id).durationMinutes)
        assertEquals(409, assertFailsWith<ApiError> { payments.redeem(host, p.id) }.status)
    }

    @Test
    fun `a settled purchase never changes again`() {
        val p = payments.startPurchase(host, plan.id, "0722000111")
        mpesa.statuses[p.checkoutRequestId!!] = StkStatus.CANCELLED
        payments.onCallback(p.checkoutRequestId, null)
        mpesa.statuses[p.checkoutRequestId!!] = StkStatus.PAID
        payments.onCallback(p.checkoutRequestId, "QWE1234567")
        assertEquals(PurchaseStatus.CANCELLED, store.purchase(p.id)!!.status)
    }

    @Test
    fun `a reused receipt number cannot block a real payment`() {
        val a = payments.startPurchase(host, plan.id, "0722000111")
        mpesa.statuses[a.checkoutRequestId!!] = StkStatus.PAID
        payments.onCallback(a.checkoutRequestId, "QWE1234567")
        val b = payments.startPurchase(host, plan.id, "0722000222")
        mpesa.statuses[b.checkoutRequestId!!] = StkStatus.PAID
        payments.onCallback(b.checkoutRequestId, "QWE1234567")
        assertEquals(PurchaseStatus.PAID, store.purchase(b.id)!!.status)
        assertNull(store.purchase(b.id)!!.mpesaReceipt)
    }

    @Test
    fun `lost callbacks are recovered by polling`() {
        val p = payments.startPurchase(host, plan.id, "0722000111")
        mpesa.statuses[p.checkoutRequestId!!] = StkStatus.PAID
        assertEquals(PurchaseStatus.PENDING, payments.purchase(host, p.id).status) // too early to query
        clock.advance(Duration.ofSeconds(20))
        assertEquals(PurchaseStatus.PAID, payments.purchase(host, p.id).status)
    }

    @Test
    fun `an unanswered prompt fails after five minutes, but a late payment still counts`() {
        val a = payments.startPurchase(host, plan.id, "0722000111")
        val b = payments.startPurchase(host, plan.id, "0722000222")
        clock.advance(Duration.ofMinutes(6))
        mpesa.statuses[b.checkoutRequestId!!] = StkStatus.PAID
        assertEquals(PurchaseStatus.FAILED, payments.purchase(host, a.id).status)
        assertEquals(PurchaseStatus.PAID, payments.purchase(host, b.id).status)
    }

    @Test
    fun `prompts to one phone are rate limited`() {
        payments.startPurchase(host, plan.id, "0722000111")
        assertEquals(429, assertFailsWith<ApiError> { payments.startPurchase(host, plan.id, "0722000111") }.status)
        fun cancelLast() {
            val id = mpesa.pushes.last().third
            mpesa.statuses[id] = StkStatus.CANCELLED
            payments.onCallback(id, null)
        }
        repeat(4) {
            cancelLast()
            payments.startPurchase(host, plan.id, "0722000111")
        }
        cancelLast()
        assertEquals(5, mpesa.pushes.size)
        assertEquals(429, assertFailsWith<ApiError> { payments.startPurchase(host, plan.id, "0722000111") }.status)
    }

    @Test
    fun `hosts cannot see or use each other's plans and purchases`() {
        val other = payments.registerHost("0799000000", "Other").host
        assertEquals(404, assertFailsWith<ApiError> { payments.startPurchase(other, plan.id, "0722000111") }.status)
        val p = payments.startPurchase(host, plan.id, "0722000111")
        assertEquals(404, assertFailsWith<ApiError> { payments.purchase(other, p.id) }.status)
        assertEquals(404, assertFailsWith<ApiError> { payments.redeem(other, p.id) }.status)
    }

    @Test
    fun `plan limits are validated`() {
        assertFailsWith<ApiError> { payments.createPlan(host, "Free", 0, 30, null) }
        assertFailsWith<ApiError> { payments.createPlan(host, "Nothing", 10, null, null) }
        assertFailsWith<ApiError> { payments.createPlan(host, "Huge", 5000, 30, null) }
    }

    @Test
    fun `earnings count only paid purchases`() {
        val a = payments.startPurchase(host, plan.id, "0722000111")
        payments.startPurchase(host, plan.id, "0722000222")
        mpesa.statuses[a.checkoutRequestId!!] = StkStatus.PAID
        payments.onCallback(a.checkoutRequestId, null)
        val e = payments.earnings(host)
        assertEquals(1, e.paidPurchases)
        assertEquals(10, e.grossKes)
        assertEquals(9, e.hostShareKes)
    }

    @Test
    fun `M-Pesa rejection fails the purchase`() {
        mpesa.reject = true
        assertEquals(502, assertFailsWith<ApiError> { payments.startPurchase(host, plan.id, "0722000111") }.status)
        assertEquals(0, store.pendingForGuest("254722000111"))
    }
}

class PaystackTest {
    @Test
    fun `only success for the exact KES amount counts as paid`() {
        assertEquals(StkStatus.PAID, PaystackClient.statusFrom("success", 2000, "KES", 20))
        assertEquals(StkStatus.FAILED, PaystackClient.statusFrom("success", 100, "KES", 20))
        assertEquals(StkStatus.FAILED, PaystackClient.statusFrom("success", 2000, "NGN", 20))
        assertEquals(StkStatus.PENDING, PaystackClient.statusFrom("abandoned", null, null, 20))
        assertEquals(StkStatus.PENDING, PaystackClient.statusFrom("ongoing", null, null, 20))
        assertEquals(StkStatus.FAILED, PaystackClient.statusFrom("failed", 2000, "KES", 20))
        assertEquals(StkStatus.FAILED, PaystackClient.statusFrom("reversed", 2000, "KES", 20))
    }

    @Test
    fun `legacy signature is checked against the secret key`() {
        val config = PaystackConfig(secretKey = "sk_test_x", customerEmailDomain = "example.test")
        val body = """{"event":"charge.success"}"""
        val mac = javax.crypto.Mac.getInstance("HmacSHA512")
        mac.init(javax.crypto.spec.SecretKeySpec("sk_test_x".toByteArray(), "HmacSHA512"))
        val sig = mac.doFinal(body.toByteArray()).joinToString("") { "%02x".format(it) }
        val clock = MutableClock()
        kotlin.test.assertTrue(PaystackClient.verifyWebhook(config, body, null, sig, clock))
        kotlin.test.assertFalse(PaystackClient.verifyWebhook(config, body + "x", null, sig, clock))
        kotlin.test.assertFalse(PaystackClient.verifyWebhook(config, body, null, null, clock))
    }
}
