package et.escrow.ops

import et.escrow.audit.AuditTrail
import et.escrow.ledger.LedgerService
import et.escrow.shared.Money
import et.escrow.shared.sum
import org.springframework.beans.factory.InitializingBean
import org.springframework.beans.factory.annotation.Value
import org.springframework.core.env.Environment
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.sql.Timestamp
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

/** The kill switches. */
@Service
class SystemFlags(
    private val jdbc: JdbcClient,
    private val audit: AuditTrail,
) {
    @Transactional(readOnly = true)
    fun isOn(flag: SystemFlag): Boolean = read(flag, "")

    /**
     * Reads [flag] under a SHARE lock, inside the caller's transaction. A concurrent change to the flag waits until
     * that transaction commits, and every transaction that starts after the change sees it: nothing slips through a
     * pause.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun lockedValue(flag: SystemFlag): Boolean = read(flag, "FOR SHARE")

    /** Moves [flag] to its safe value at once (e.g. pauses payouts). One operator, or the system, may do this alone. */
    @Transactional
    fun makeSafe(
        flag: SystemFlag,
        actor: String,
        reason: String,
    ): Boolean = set(flag, flag.safeValue, actor, reason, approval = null)

    fun pausePayouts(
        actor: String,
        reason: String,
    ) = makeSafe(SystemFlag.PAYOUTS_PAUSED, actor, reason)

    /** Moves [flag] away from its safe value under [approval]; the database checks the approval grants exactly this. */
    internal fun setApproved(
        flag: SystemFlag,
        enabled: Boolean,
        approval: Approval,
    ) = set(flag, enabled, approval.decidedBy!!, approval.reason, approval.id)

    private fun set(
        flag: SystemFlag,
        enabled: Boolean,
        actor: String,
        reason: String,
        approval: UUID?,
    ): Boolean {
        val changed =
            jdbc
                .sql(
                    """
                    UPDATE system_flags SET enabled = :enabled, updated_by = :actor, reason = :reason, approval_id = :approval
                    WHERE key = :key AND enabled IS DISTINCT FROM :enabled
                    """.trimIndent(),
                ).param("enabled", enabled)
                .param("actor", actor)
                .param("reason", reason)
                .param("approval", approval)
                .param("key", flag.key)
                .update() == 1
        if (changed) audit.record(ENTITY, flag.key, actor, "SET", after = mapOf("enabled" to enabled, "reason" to reason))
        return changed
    }

    private fun read(
        flag: SystemFlag,
        lock: String,
    ): Boolean =
        jdbc
            .sql("SELECT enabled FROM system_flags WHERE key = :key $lock")
            .param("key", flag.key)
            .query(Boolean::class.java)
            .optional()
            .orElseThrow { IllegalStateException("system flag ${flag.key} is missing") }

    companion object {
        const val ENTITY = "system_flag"
    }
}

/**
 * Limits on money in motion. Each value is seeded once from `ops.limits.<name>` (decimal birr). From then on one operator
 * may lower it ([lower]); raising it needs an approved SET_LIMIT request. The database enforces both.
 */
@Service
class Limits(
    private val jdbc: JdbcClient,
    private val ledger: LedgerService,
    private val audit: AuditTrail,
    private val environment: Environment,
    @param:Value("\${ops.limits.zone:Africa/Addis_Ababa}") private val zone: ZoneId,
) : InitializingBean {
    override fun afterPropertiesSet() {
        for (limit in Limit.entries) {
            val configured = environment.getProperty("ops.limits.${limit.property}") ?: DEFAULTS.getValue(limit)
            jdbc
                .sql(
                    "INSERT INTO ops_limits (name, value, updated_by) VALUES (:name, :value, 'system:config') ON CONFLICT (name) DO NOTHING",
                ).param("name", limit.name)
                .param("value", Money.parse(configured).centimes)
                .update()
        }
    }

    @Transactional(readOnly = true)
    fun get(limit: Limit): Money =
        Money.ofCentimes(
            jdbc
                .sql("SELECT value FROM ops_limits WHERE name = :name")
                .param("name", limit.name)
                .query(Long::class.java)
                .single(),
        )

    /** Refuses an escrow larger than the per-escrow limit. */
    fun checkEscrowAmount(amount: Money) {
        val max = get(Limit.ESCROW_AMOUNT_MAX)
        if (amount > max) throw LimitExceededException(Limit.ESCROW_AMOUNT_MAX, max, amount)
    }

    /** Refuses new exposure that would take the cash held at providers beyond the global limit. */
    @Transactional(readOnly = true)
    fun checkNewExposure(amount: Money) {
        val max = get(Limit.GLOBAL_HELD_MAX)
        val held = heldAtProviders()
        if (held + amount > max) throw LimitExceededException(Limit.GLOBAL_HELD_MAX, max, held + amount)
    }

    /** Cash currently held across every provider account, from the ledger. */
    @Transactional(readOnly = true)
    fun heldAtProviders(): Money = ledger.accountsWithPrefix(PROVIDER_CASH).map { ledger.balance(it.code) }.sum()

    /**
     * Reserves [amount] of today's payout allowance, inside the caller's payout transaction. False when it would exceed
     * the daily limit. A conditional increment on one row per day: concurrent payouts cannot overshoot, and the row is
     * locked only until the payout transaction commits.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun reservePayout(amount: Money): Boolean {
        jdbc
            .sql("INSERT INTO ops_daily_payouts (day) VALUES ((now() AT TIME ZONE :zone)::date) ON CONFLICT (day) DO NOTHING")
            .param("zone", zone.id)
            .update()
        return jdbc
            .sql(
                """
                UPDATE ops_daily_payouts SET total = total + :amount
                WHERE day = (now() AT TIME ZONE :zone)::date AND total + :amount <= (SELECT value FROM ops_limits WHERE name = 'DAILY_PAYOUT_MAX')
                """.trimIndent(),
            ).param("amount", amount.centimes)
            .param("zone", zone.id)
            .update() == 1
    }

    /** Gives back the allowance of a payout submitted at [submittedAt] that is now known not to have been made. */
    @Transactional
    fun releasePayout(
        amount: Money,
        submittedAt: Instant,
    ) {
        jdbc
            .sql(
                """
                UPDATE ops_daily_payouts SET total = greatest(total - :amount, 0)
                WHERE day = (CAST(:at AS timestamptz) AT TIME ZONE :zone)::date
                """.trimIndent(),
            ).param("amount", amount.centimes)
            .param("at", Timestamp.from(submittedAt))
            .param("zone", zone.id)
            .update()
    }

    /** Payout allowance used today. */
    @Transactional(readOnly = true)
    fun reservedToday(): Money =
        Money.ofCentimes(
            jdbc
                .sql("SELECT coalesce((SELECT total FROM ops_daily_payouts WHERE day = (now() AT TIME ZONE :zone)::date), 0)")
                .param("zone", zone.id)
                .query(Long::class.java)
                .single(),
        )

    /**
     * Lowers [limit] to [value] at once: one operator may, because a lower limit only holds money back (raising it again
     * is SET_LIMIT maker-checker). The database refuses anything but a lowering without an approval.
     */
    @Transactional
    fun lower(
        limit: Limit,
        value: Money,
        operator: String,
        reason: String,
    ) {
        require(value.isPositive) { "a limit must stay above zero" }
        val before = get(limit)
        require(value < before) { "${limit.name} is ${before.toPlainString()} ETB; lowering means a smaller value" }
        val lowered =
            jdbc
                .sql("UPDATE ops_limits SET value = :value, updated_by = :by, approval_id = NULL WHERE name = :name AND value > :value")
                .param("value", value.centimes)
                .param("by", operator)
                .param("name", limit.name)
                .update()
        check(lowered == 1) { "${limit.name} changed meanwhile" }
        audit.record(
            "ops_limit",
            limit.name,
            operator,
            "LOWERED",
            before = mapOf("value" to before.toPlainString()),
            after = mapOf("value" to value.toPlainString(), "reason" to reason),
        )
    }

    internal fun setApproved(
        limit: Limit,
        value: Money,
        approval: Approval,
    ) {
        jdbc
            .sql("UPDATE ops_limits SET value = :value, updated_by = :by, approval_id = :approval WHERE name = :name")
            .param("value", value.centimes)
            .param("by", approval.decidedBy)
            .param("approval", approval.id)
            .param("name", limit.name)
            .update()
    }

    private companion object {
        const val PROVIDER_CASH = "asset:provider:"

        /** Prototype placeholders; production values come from configuration, then maker-checker. */
        val DEFAULTS =
            mapOf(
                Limit.ESCROW_AMOUNT_MAX to "100000.00",
                Limit.DAILY_PAYOUT_MAX to "1000000.00",
                Limit.GLOBAL_HELD_MAX to "10000000.00",
                Limit.VERIFY_ONLY_CAP to "2000.00",
            )
    }
}

/** SET_FLAG {key, enabled}: moves a flag away from its safe value, e.g. resumes payouts. */
@Component
class SetFlagHandler(
    private val flags: SystemFlags,
) : ApprovalHandler {
    override val action = "SET_FLAG"

    override fun validate(payload: Map<String, Any?>) {
        val flag = flag(payload)
        val enabled = payload["enabled"] as? Boolean ?: throw IllegalArgumentException("SET_FLAG needs a boolean 'enabled'")
        require(enabled != flag.safeValue) { "moving ${flag.key} to its safe value needs no approval" }
    }

    override fun execute(approval: Approval) {
        validate(approval.payload)
        flags.setApproved(flag(approval.payload), approval.boolean("enabled"), approval)
    }

    private fun flag(payload: Map<String, Any?>) =
        SystemFlag.entries.find { it.key == payload["key"] } ?: throw IllegalArgumentException("unknown flag '${payload["key"]}'")
}

/** SET_LIMIT {name, value (centimes)}. */
@Component
class SetLimitHandler(
    private val limits: Limits,
) : ApprovalHandler {
    override val action = "SET_LIMIT"

    override fun validate(payload: Map<String, Any?>) {
        Limit.valueOf(payload["name"] as? String ?: throw IllegalArgumentException("SET_LIMIT needs 'name'"))
        val value = (payload["value"] as? Number)?.toLong() ?: throw IllegalArgumentException("SET_LIMIT needs a numeric 'value'")
        require(value > 0) { "a limit must be positive" }
    }

    override fun execute(approval: Approval) {
        validate(approval.payload)
        limits.setApproved(Limit.valueOf(approval.string("name")), Money.ofCentimes(approval.long("value")), approval)
    }
}
