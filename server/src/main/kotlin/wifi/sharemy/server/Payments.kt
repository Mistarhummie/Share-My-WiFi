package wifi.sharemy.server

import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64

class ApiError(val status: Int, override val message: String) : RuntimeException(message)

data class NewHost(val host: Host, val token: String)

data class Earnings(val paidPurchases: Int, val grossKes: Long, val platformFeeKes: Long, val hostShareKes: Long)

/**
 * Hosts, plans and M-Pesa purchases.
 *
 * Trust rules:
 * - A purchase becomes PAID only after Safaricom's own STK Query says so. A callback is a hint to go
 *   and check, never proof: Daraja callbacks are not signed, so anyone who learns the URL could forge one.
 * - The amount is always the plan's price, set by the server, never by the client.
 * - A purchase can be settled once and redeemed once.
 * - STK prompts to one phone number are rate limited, so nobody can use us to spam a stranger's phone.
 */
class Payments(
    private val store: Store,
    private val mpesa: Mpesa,
    private val clock: Clock = Clock.systemUTC(),
    private val platformFeePercent: Int = 10,
    private val random: SecureRandom = SecureRandom(),
) {
    // ---- Hosts ----

    fun registerHost(phone: String, displayName: String): NewHost {
        val msisdn = normalisePhone(phone) ?: throw ApiError(400, "Enter a Safaricom number like 0712 345 678")
        val name = displayName.trim()
        if (name.length !in 1..40) throw ApiError(400, "Name must be 1 to 40 characters")
        val token = randomToken(32)
        val host = Host(randomId("h"), msisdn, name, clock.instant())
        store.insertHost(host, sha256(token))
        return NewHost(host, token)
    }

    fun authenticate(bearer: String?): Host {
        val token = bearer?.removePrefix("Bearer ")?.trim()?.takeIf { it.isNotEmpty() } ?: throw ApiError(401, "Sign in required")
        // Tokens are looked up by hash: a database leak does not reveal usable tokens.
        return store.hostByTokenHash(sha256(token)) ?: throw ApiError(401, "Sign in required")
    }

    // ---- Plans ----

    fun createPlan(host: Host, name: String, priceKes: Int, durationMinutes: Int?, dataMb: Int?): Plan {
        if (name.trim().length !in 1..30) throw ApiError(400, "Plan name must be 1 to 30 characters")
        if (priceKes !in 1..1000) throw ApiError(400, "Price must be between KES 1 and KES 1,000")
        if (durationMinutes == null && dataMb == null) throw ApiError(400, "A plan needs a time limit, a data limit, or both")
        if (durationMinutes != null && durationMinutes !in 5..(7 * 24 * 60)) throw ApiError(400, "Time must be 5 minutes to 7 days")
        if (dataMb != null && dataMb !in 10..50_000) throw ApiError(400, "Data must be 10 MB to 50 GB")
        val plan = Plan(randomId("p"), host.id, name.trim(), priceKes, durationMinutes, dataMb, active = true)
        store.insertPlan(plan)
        return plan
    }

    fun plans(host: Host): List<Plan> = store.plansForHost(host.id)

    fun setPlanActive(host: Host, planId: String, active: Boolean) {
        val plan = store.plan(planId)?.takeIf { it.hostId == host.id } ?: throw ApiError(404, "Plan not found")
        store.setPlanActive(plan.id, active)
    }

    // ---- Purchases ----

    /** Starts a purchase: asks M-Pesa to show the guest a PIN prompt for the plan's price. */
    fun startPurchase(host: Host, planId: String, guestPhone: String): Purchase {
        val plan = store.plan(planId)?.takeIf { it.hostId == host.id && it.active } ?: throw ApiError(404, "Plan not found")
        val phone = normalisePhone(guestPhone) ?: throw ApiError(400, "Enter a Safaricom number like 0712 345 678")
        val now = clock.instant()

        if (store.pendingForGuest(phone) >= 1) throw ApiError(429, "There is already a payment prompt waiting on that phone")
        if (store.countPurchasesSince("guest_phone", phone, now.minus(Duration.ofMinutes(10))) >= 5) {
            throw ApiError(429, "Too many payment prompts to that phone. Try again in a few minutes")
        }
        if (store.countPurchasesSince("host_id", host.id, now.minus(Duration.ofMinutes(10))) >= 60) {
            throw ApiError(429, "Too many payments started. Try again in a few minutes")
        }

        val purchase = Purchase(
            id = randomId("u"), hostId = host.id, planId = plan.id, guestPhone = phone, amountKes = plan.priceKes,
            status = PurchaseStatus.PENDING, checkoutRequestId = null, mpesaReceipt = null,
            createdAt = now, updatedAt = now, lastQueriedAt = null, redeemedAt = null,
        )
        store.insertPurchase(purchase)
        return when (val r = mpesa.stkPush(phone, plan.priceKes, "SMW" + purchase.id.takeLast(8), "WiFi ${plan.name}")) {
            is StkPushResult.Accepted -> {
                store.setCheckout(purchase.id, r.checkoutRequestId, now)
                store.purchase(purchase.id)!!
            }
            is StkPushResult.Rejected -> {
                store.settle(purchase.id, PurchaseStatus.FAILED, null, now)
                throw ApiError(502, r.message)
            }
        }
    }

    /** Current state of a purchase, checking with Safaricom if it has been pending for a while. */
    fun purchase(host: Host, id: String): Purchase {
        val p = store.purchase(id)?.takeIf { it.hostId == host.id } ?: throw ApiError(404, "Purchase not found")
        if (p.status != PurchaseStatus.PENDING || p.checkoutRequestId == null) return p
        val now = clock.instant()
        val age = Duration.between(p.createdAt, now)
        val sinceQuery = p.lastQueriedAt?.let { Duration.between(it, now) }
        if (age >= Duration.ofMinutes(5)) {
            // Safaricom gives up on an unanswered prompt after about a minute. Check one last time,
            // so a late payment is never thrown away, then stop waiting.
            if (reconcile(p) == StkStatus.PENDING) store.settle(p.id, PurchaseStatus.FAILED, null, now)
        } else if (age >= Duration.ofSeconds(15) && (sinceQuery == null || sinceQuery >= Duration.ofSeconds(10))) {
            reconcile(p)
        }
        return store.purchase(id)!!
    }

    /**
     * Handles Daraja's callback. The body only tells us which purchase to re-check; the status always
     * comes from our own STK Query to Safaricom.
     */
    fun onCallback(checkoutRequestId: String?, receipt: String?) {
        val p = checkoutRequestId?.let(store::purchaseByCheckout) ?: return
        if (p.status != PurchaseStatus.PENDING) return
        reconcile(p, receipt)
    }

    private fun reconcile(p: Purchase, receiptHint: String? = null): StkStatus {
        val now = clock.instant()
        store.markQueried(p.id, now)
        val status = mpesa.query(p.checkoutRequestId!!)
        when (status) {
            StkStatus.PAID -> {
                // The receipt number is only a record for support; a reused or malformed one is dropped.
                val receipt = receiptHint?.takeIf { RECEIPT.matches(it) }
                val settled = try {
                    store.settle(p.id, PurchaseStatus.PAID, receipt, now)
                } catch (e: java.sql.SQLException) {
                    false
                }
                if (!settled) store.settle(p.id, PurchaseStatus.PAID, null, now)
            }
            StkStatus.CANCELLED -> store.settle(p.id, PurchaseStatus.CANCELLED, null, now)
            StkStatus.FAILED -> store.settle(p.id, PurchaseStatus.FAILED, null, now)
            StkStatus.PENDING -> Unit
        }
        return status
    }

    /** Hands the plan's limits to the host app, once per paid purchase. */
    fun redeem(host: Host, id: String): Plan {
        val p = store.purchase(id)?.takeIf { it.hostId == host.id } ?: throw ApiError(404, "Purchase not found")
        if (p.status != PurchaseStatus.PAID) throw ApiError(409, "This purchase is not paid")
        if (!store.redeem(p.id, clock.instant())) throw ApiError(409, "This purchase was already used")
        return store.plan(p.planId)!!
    }

    fun earnings(host: Host): Earnings {
        val (count, gross) = store.paidTotalForHost(host.id)
        val fee = gross * platformFeePercent / 100
        return Earnings(count, gross, fee, gross - fee)
    }

    private fun randomId(prefix: String) = prefix + randomToken(12)

    private fun randomToken(bytes: Int): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(bytes).also(random::nextBytes))

    companion object {
        private val RECEIPT = Regex("^[A-Z0-9]{10}$")

        /**
         * Accepts 07XXXXXXXX, 01XXXXXXXX, +2547..., 2547... (spaces and dashes ignored) and returns the
         * 2547XXXXXXXX / 2541XXXXXXXX form Daraja expects, or null.
         */
        fun normalisePhone(input: String): String? {
            val digits = input.filter { !it.isWhitespace() && it != '-' }.removePrefix("+")
            if (!digits.all(Char::isDigit)) return null
            val national = when {
                digits.startsWith("254") && digits.length == 12 -> digits.substring(3)
                digits.startsWith("0") && digits.length == 10 -> digits.substring(1)
                digits.length == 9 -> digits
                else -> return null
            }
            if (national[0] != '7' && national[0] != '1') return null
            return "254$national"
        }

        fun sha256(text: String): String =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
