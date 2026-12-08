package wifi.sharemy.server

import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.time.Instant

data class Host(val id: String, val phone: String, val displayName: String, val createdAt: Instant)

data class Plan(
    val id: String,
    val hostId: String,
    val name: String,
    val priceKes: Int,
    val durationMinutes: Int?,
    val dataMb: Int?,
    val active: Boolean,
)

enum class PurchaseStatus { PENDING, PAID, CANCELLED, FAILED }

data class Purchase(
    val id: String,
    val hostId: String,
    val planId: String,
    val guestPhone: String,
    val amountKes: Int,
    val status: PurchaseStatus,
    val checkoutRequestId: String?,
    val mpesaReceipt: String?,
    val createdAt: Instant,
    val updatedAt: Instant,
    val lastQueriedAt: Instant?,
    val redeemedAt: Instant?,
)

/**
 * SQLite storage. One connection, serialised with a lock: plenty for an MVP, and SQLite's
 * single-writer model makes it the safe choice anyway. Swap for Postgres when it outgrows this.
 */
class Store(url: String = "jdbc:sqlite:sharemywifi.db") : AutoCloseable {
    private val conn: Connection = DriverManager.getConnection(url)

    init {
        conn.createStatement().use { s ->
            s.executeUpdate("PRAGMA foreign_keys = ON")
            s.executeUpdate(
                """CREATE TABLE IF NOT EXISTS hosts (
                    id TEXT PRIMARY KEY, phone TEXT NOT NULL, display_name TEXT NOT NULL,
                    token_hash TEXT NOT NULL UNIQUE, created_at INTEGER NOT NULL)""",
            )
            s.executeUpdate(
                """CREATE TABLE IF NOT EXISTS plans (
                    id TEXT PRIMARY KEY, host_id TEXT NOT NULL REFERENCES hosts(id), name TEXT NOT NULL,
                    price_kes INTEGER NOT NULL, duration_minutes INTEGER, data_mb INTEGER, active INTEGER NOT NULL)""",
            )
            s.executeUpdate(
                """CREATE TABLE IF NOT EXISTS purchases (
                    id TEXT PRIMARY KEY, host_id TEXT NOT NULL REFERENCES hosts(id), plan_id TEXT NOT NULL REFERENCES plans(id),
                    guest_phone TEXT NOT NULL, amount_kes INTEGER NOT NULL, status TEXT NOT NULL,
                    checkout_request_id TEXT UNIQUE, mpesa_receipt TEXT UNIQUE,
                    created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL, last_queried_at INTEGER, redeemed_at INTEGER)""",
            )
            s.executeUpdate("CREATE INDEX IF NOT EXISTS purchases_guest ON purchases(guest_phone, created_at)")
            s.executeUpdate("CREATE INDEX IF NOT EXISTS purchases_host ON purchases(host_id, created_at)")
        }
    }

    @Synchronized
    fun insertHost(host: Host, tokenHash: String) = update(
        "INSERT INTO hosts VALUES (?,?,?,?,?)", host.id, host.phone, host.displayName, tokenHash, host.createdAt.toEpochMilli(),
    )

    @Synchronized
    fun hostByTokenHash(tokenHash: String): Host? =
        queryOne("SELECT * FROM hosts WHERE token_hash = ?", tokenHash) { Host(it.getString("id"), it.getString("phone"), it.getString("display_name"), Instant.ofEpochMilli(it.getLong("created_at"))) }

    @Synchronized
    fun insertPlan(p: Plan) = update(
        "INSERT INTO plans VALUES (?,?,?,?,?,?,?)", p.id, p.hostId, p.name, p.priceKes, p.durationMinutes, p.dataMb, if (p.active) 1 else 0,
    )

    @Synchronized
    fun plan(id: String): Plan? = queryOne("SELECT * FROM plans WHERE id = ?", id, mapper = ::plan)

    @Synchronized
    fun plansForHost(hostId: String): List<Plan> = queryAll("SELECT * FROM plans WHERE host_id = ? ORDER BY price_kes", hostId, mapper = ::plan)

    @Synchronized
    fun setPlanActive(id: String, active: Boolean) = update("UPDATE plans SET active = ? WHERE id = ?", if (active) 1 else 0, id)

    @Synchronized
    fun insertPurchase(p: Purchase) = update(
        "INSERT INTO purchases VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
        p.id, p.hostId, p.planId, p.guestPhone, p.amountKes, p.status.name, p.checkoutRequestId, p.mpesaReceipt,
        p.createdAt.toEpochMilli(), p.updatedAt.toEpochMilli(), p.lastQueriedAt?.toEpochMilli(), p.redeemedAt?.toEpochMilli(),
    )

    @Synchronized
    fun purchase(id: String): Purchase? = queryOne("SELECT * FROM purchases WHERE id = ?", id, mapper = ::purchase)

    @Synchronized
    fun purchaseByCheckout(checkoutRequestId: String): Purchase? =
        queryOne("SELECT * FROM purchases WHERE checkout_request_id = ?", checkoutRequestId, mapper = ::purchase)

    @Synchronized
    fun setCheckout(id: String, checkoutRequestId: String, now: Instant) =
        update("UPDATE purchases SET checkout_request_id = ?, updated_at = ? WHERE id = ?", checkoutRequestId, now.toEpochMilli(), id)

    /**
     * Moves a purchase out of PENDING. Only a PENDING purchase can change, so a late or replayed
     * callback can never turn a failed purchase into a paid one or pay twice. Returns true if it changed.
     */
    @Synchronized
    fun settle(id: String, status: PurchaseStatus, receipt: String?, now: Instant): Boolean = update(
        "UPDATE purchases SET status = ?, mpesa_receipt = ?, updated_at = ? WHERE id = ? AND status = 'PENDING'",
        status.name, receipt, now.toEpochMilli(), id,
    ) == 1

    @Synchronized
    fun markQueried(id: String, now: Instant) = update("UPDATE purchases SET last_queried_at = ? WHERE id = ?", now.toEpochMilli(), id)

    /** Marks a paid purchase as used. Returns false if it was already redeemed or is not paid. */
    @Synchronized
    fun redeem(id: String, now: Instant): Boolean = update(
        "UPDATE purchases SET redeemed_at = ? WHERE id = ? AND status = 'PAID' AND redeemed_at IS NULL", now.toEpochMilli(), id,
    ) == 1

    @Synchronized
    fun countPurchasesSince(column: String, value: String, since: Instant): Int {
        require(column == "guest_phone" || column == "host_id")
        return queryOne("SELECT COUNT(*) AS n FROM purchases WHERE $column = ? AND created_at >= ?", value, since.toEpochMilli()) { it.getInt("n") } ?: 0
    }

    @Synchronized
    fun pendingForGuest(phone: String): Int =
        queryOne("SELECT COUNT(*) AS n FROM purchases WHERE guest_phone = ? AND status = 'PENDING'", phone) { it.getInt("n") } ?: 0

    @Synchronized
    fun paidTotalForHost(hostId: String): Pair<Int, Long> = queryOne(
        "SELECT COUNT(*) AS n, COALESCE(SUM(amount_kes), 0) AS total FROM purchases WHERE host_id = ? AND status = 'PAID'", hostId,
    ) { it.getInt("n") to it.getLong("total") } ?: (0 to 0L)

    private fun plan(r: ResultSet) = Plan(
        r.getString("id"), r.getString("host_id"), r.getString("name"), r.getInt("price_kes"),
        r.getObject("duration_minutes")?.let { (it as Number).toInt() }, r.getObject("data_mb")?.let { (it as Number).toInt() },
        r.getInt("active") == 1,
    )

    private fun purchase(r: ResultSet) = Purchase(
        r.getString("id"), r.getString("host_id"), r.getString("plan_id"), r.getString("guest_phone"), r.getInt("amount_kes"),
        PurchaseStatus.valueOf(r.getString("status")), r.getString("checkout_request_id"), r.getString("mpesa_receipt"),
        Instant.ofEpochMilli(r.getLong("created_at")), Instant.ofEpochMilli(r.getLong("updated_at")),
        r.getObject("last_queried_at")?.let { Instant.ofEpochMilli((it as Number).toLong()) },
        r.getObject("redeemed_at")?.let { Instant.ofEpochMilli((it as Number).toLong()) },
    )

    private fun update(sql: String, vararg args: Any?): Int = conn.prepareStatement(sql).use { st ->
        args.forEachIndexed { i, a -> st.setObject(i + 1, a) }
        st.executeUpdate()
    }

    private fun <T> queryAll(sql: String, vararg args: Any?, mapper: (ResultSet) -> T): List<T> = conn.prepareStatement(sql).use { st ->
        args.forEachIndexed { i, a -> st.setObject(i + 1, a) }
        st.executeQuery().use { rs -> buildList { while (rs.next()) add(mapper(rs)) } }
    }

    private fun <T> queryOne(sql: String, vararg args: Any?, mapper: (ResultSet) -> T): T? = queryAll(sql, *args, mapper = mapper).firstOrNull()

    override fun close() = conn.close()
}
