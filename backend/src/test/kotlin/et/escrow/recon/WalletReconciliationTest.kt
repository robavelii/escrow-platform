package et.escrow.recon

import et.escrow.TestcontainersConfiguration
import et.escrow.ledger.AccountCode
import et.escrow.ledger.AccountType
import et.escrow.ledger.BalanceStrategy
import et.escrow.ledger.JournalRequest
import et.escrow.ledger.LedgerService
import et.escrow.ledger.Posting
import et.escrow.ops.AlertSeverity
import et.escrow.ops.Alerts
import et.escrow.ops.Approvals
import et.escrow.ops.IllegalApprovalException
import et.escrow.ops.SystemFlag
import et.escrow.ops.SystemFlags
import et.escrow.payments.IntentStatus
import et.escrow.payments.PayoutSettled
import et.escrow.recon.WalletReconciliation.Companion.KIND_SHORTFALL
import et.escrow.recon.WalletReconciliation.Companion.KIND_STALE
import et.escrow.recon.WalletReconciliation.Companion.KIND_SURPLUS
import et.escrow.recon.WalletReconciliation.Companion.cashAccount
import et.escrow.recon.WalletReconciliation.Companion.inFlightAccount
import et.escrow.shared.Ids
import et.escrow.shared.Money
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationEventPublisher
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@SpringBootTest(
    properties = [
        "audit.anchors.enabled=false",
        "ledger.snapshots.enabled=false",
        "escrow.timers.enabled=false",
        "payments.payouts.enabled=false",
        "payments.resolver.enabled=false",
        "payments.inbox.enabled=false",
        "payments.deposit-claims.enabled=false",
        "recon.enabled=false",
        "payments.telebirr.wallet-id=recon-main",
        "recon.max-observation-age=PT30M",
        "recon.surplus-grace=PT1H",
    ],
)
@Import(TestcontainersConfiguration::class)
class WalletReconciliationTest
    @Autowired
    constructor(
        private val recon: WalletReconciliation,
        private val ledger: LedgerService,
        private val flags: SystemFlags,
        private val approvals: Approvals,
        private val alerts: Alerts,
        private val jdbc: JdbcClient,
        private val tx: TransactionTemplate,
        private val events: ApplicationEventPublisher,
    ) {
        private val tag = Ids.newId().toString().takeLast(12)
        private var sequence = 0
        private val maker = "user:operator-maker"
        private val checker = "user:operator-checker"

        /** A fresh wallet per test: the ledger is append-only, so tests never share balances. */
        private fun wallet() = "w$tag-${sequence++}"

        private fun m(amount: String) = Money.parse(amount)

        private fun funding(wallet: String) = AccountCode("liability:recon_test:$wallet")

        private fun move(
            wallet: String,
            kind: String,
            from: AccountCode,
            to: AccountCode,
            amount: String,
        ) {
            ledger.openAccount(cashAccount(wallet), AccountType.ASSET, BalanceStrategy.SNAPSHOT)
            ledger.openAccount(inFlightAccount(wallet), AccountType.CLEARING, BalanceStrategy.SNAPSHOT)
            ledger.openAccount(funding(wallet), AccountType.LIABILITY, BalanceStrategy.SNAPSHOT)
            ledger.post(
                JournalRequest("recon-$tag-${sequence++}", kind, listOf(Posting.debit(from, m(amount)), Posting.credit(to, m(amount)))),
            )
        }

        /** Money reached the wallet and the ledger recorded it. */
        private fun deposit(
            wallet: String,
            amount: String,
        ) = move(wallet, "DEPOSIT_CONFIRMED", cashAccount(wallet), funding(wallet), amount)

        /** A payout was handed over; the cash stays on the books until its outcome is recorded. */
        private fun submitPayout(
            wallet: String,
            amount: String,
        ) = move(wallet, "PAYOUT_SUBMITTED", funding(wallet), inFlightAccount(wallet), amount)

        private fun confirmPayout(
            wallet: String,
            amount: String,
        ) = move(wallet, "PAYOUT_CONFIRMED", inFlightAccount(wallet), cashAccount(wallet), amount)

        private fun observe(
            wallet: String,
            balance: String,
            at: Instant = Instant.now(),
        ) = recon.record(wallet, m(balance), at, BalanceSource.DEVICE_USSD, "device:test", asOf = at)

        private fun paused() = flags.isOn(SystemFlag.PAYOUTS_PAUSED) to flags.isOn(SystemFlag.VERIFY_ONLY_FUNDING_PAUSED)

        private fun openAlerts(wallet: String) = alerts.open().filter { it.subject == wallet }

        private fun resume() {
            for (flag in listOf(SystemFlag.PAYOUTS_PAUSED, SystemFlag.VERIFY_ONLY_FUNDING_PAUSED)) {
                if (flags.isOn(flag)) {
                    approvals.approve(
                        approvals.request("SET_FLAG", mapOf("key" to flag.key, "enabled" to false), "test", maker).id,
                        checker,
                    )
                }
            }
        }

        /** Leaves no pause or open alert behind for other tests. */
        @AfterEach
        fun reset() {
            resume()
            alerts
                .open()
                .filter { it.subject.startsWith("w$tag") || it.subject == "recon-main" }
                .forEach { alerts.acknowledge(it.id, checker, "test cleanup") }
        }

        @Test
        fun `the wallet may hold anything from the ledger's cash less payouts in flight up to the cash`() {
            val wallet = wallet()
            deposit(wallet, "1000.00")
            submitPayout(wallet, "200.00")
            Thread.sleep(5)
            for (balance in listOf("800.00", "900.00", "1000.00")) {
                val result = observe(wallet, balance)
                assertEquals(ReconStatus.MATCHED, result.status, "the payout in flight may or may not have left: $balance")
                assertEquals(Money.ZERO, result.difference)
                assertEquals(m("1000.00"), result.ledgerCash)
                assertEquals(m("200.00"), result.inFlight)
            }
            confirmPayout(wallet, "200.00")
            Thread.sleep(5)
            assertEquals(ReconStatus.MATCHED, observe(wallet, "800.00").status)
            assertEquals(ReconStatus.SURPLUS, observe(wallet, "1000.00").status, "a confirmed payout has left the wallet")
            assertEquals(false to false, paused())
            assertTrue(openAlerts(wallet).isEmpty())
        }

        @Test
        @Tag("security")
        fun `one centime short pauses payouts and verify-only funding and raises one critical alert`() {
            val wallet = wallet()
            deposit(wallet, "1000.00")
            Thread.sleep(5)
            val result = observe(wallet, "999.99")
            assertEquals(ReconStatus.SHORTFALL, result.status)
            assertEquals(m("-0.01"), result.difference)
            assertEquals(true to true, paused())

            val alert = openAlerts(wallet).single()
            assertEquals(KIND_SHORTFALL, alert.kind)
            assertEquals(AlertSeverity.CRITICAL, alert.severity)
            observe(wallet, "999.99")
            assertEquals(2, openAlerts(wallet).single().occurrences, "a persisting shortfall does not open a second alert")

            // One operator cannot lift the pause, and acknowledging the alert does not lift it either.
            val request = approvals.request("SET_FLAG", mapOf("key" to "payouts_paused", "enabled" to false), "looks fine", maker)
            assertFailsWith<IllegalApprovalException> { approvals.approve(request.id, maker) }
            alerts.acknowledge(alert.id, checker, "investigating")
            assertEquals(true to true, paused())
            approvals.cancel(request.id, maker)

            // Two operators can, but the next run pauses again while the wallet is still short.
            resume()
            assertEquals(false to false, paused())
            assertEquals(ReconStatus.SHORTFALL, recon.reconcile(wallet, ReconTrigger.SCHEDULE).status)
            assertEquals(true to true, paused())
            assertNotEquals(alert.id, openAlerts(wallet).single().id, "a new shortfall after acknowledgement is a new alert")
        }

        @Test
        @Tag("security")
        fun `a device balance that hides a shortfall does not cancel an operator reading that shows it`() {
            val wallet = wallet()
            deposit(wallet, "1000.00")
            Thread.sleep(5)
            val operatorAt = Instant.now()
            Thread.sleep(5)
            val now = Instant.now()
            // The device says the wallet is whole, and its reading is the most recent one.
            assertEquals(ReconStatus.MATCHED, observe(wallet, "1000.00", now).status)
            // An operator read the phone just before and saw money missing: judged on its own, it pauses.
            val operator = recon.record(wallet, m("700.00"), operatorAt, BalanceSource.OPERATOR, maker, asOf = now)
            assertEquals(ReconStatus.SHORTFALL, operator.status)
            assertEquals(m("-300.00"), operator.difference)
            assertEquals(true to true, paused())
            // The next cycle sees the device's reading again, but never lifts the pause.
            assertEquals(ReconStatus.MATCHED, recon.reconcile(wallet, ReconTrigger.SCHEDULE, now).status)
            assertEquals(true to true, paused())
        }

        @Test
        @Tag("security")
        fun `the scheduled cycle pauses a wallet gone unobserved, and running it again never resumes`() {
            assertEquals(ReconStatus.MATCHED, observe("recon-main", "0.00").status)
            val nextCycles = Instant.now().plus(31, ChronoUnit.MINUTES)
            assertEquals(ReconStatus.STALE, recon.reconcileAll(ReconTrigger.SCHEDULE, nextCycles).single().status)
            assertEquals(true to true, paused())
            assertEquals(ReconStatus.MATCHED, observe("recon-main", "0.00", nextCycles).status)
            recon.reconcileAll(ReconTrigger.SCHEDULE, nextCycles)
            assertEquals(true to true, paused(), "only two operators resume")
        }

        @Test
        fun `the ledger is read as it stood when the balance was observed`() {
            val wallet = wallet()
            deposit(wallet, "1000.00")
            Thread.sleep(5)
            val seen = Instant.now()
            Thread.sleep(5)
            deposit(wallet, "500.00")
            assertEquals(m("1500.00"), ledger.balance(cashAccount(wallet)))

            val result = recon.record(wallet, m("1000.00"), seen, BalanceSource.DEVICE_SMS, "device:test")
            assertEquals(ReconStatus.MATCHED, result.status, "a deposit recorded after the observation cannot be in it")
            assertEquals(m("1000.00"), result.ledgerCash)
            assertEquals(false to false, paused())
        }

        @Test
        fun `a wallet nobody has observed recently is stale and pauses`() {
            val never = wallet()
            val stale = recon.reconcile(never, ReconTrigger.SCHEDULE)
            assertEquals(ReconStatus.STALE, stale.status)
            assertNull(stale.observed)
            assertEquals(true to true, paused())
            assertEquals(KIND_STALE, openAlerts(never).single().kind)
            resume()

            val quiet = wallet()
            deposit(quiet, "100.00")
            Thread.sleep(5)
            assertEquals(ReconStatus.MATCHED, observe(quiet, "100.00").status)
            assertEquals(false to false, paused())
            val later = Instant.now().plus(31, ChronoUnit.MINUTES)
            assertEquals(ReconStatus.STALE, recon.reconcile(quiet, ReconTrigger.SCHEDULE, later).status)
            assertEquals(true to true, paused())
        }

        @Test
        fun `a surplus never pauses and alerts only once it has lasted the grace period`() {
            val wallet = wallet()
            deposit(wallet, "100.00")
            Thread.sleep(5)
            val start = Instant.now()
            assertEquals(m("50.00"), observe(wallet, "150.00", start).difference)
            observe(wallet, "150.00", start.plus(30, ChronoUnit.MINUTES))
            assertTrue(openAlerts(wallet).isEmpty(), "a deposit not yet recorded is normal for a while")

            assertEquals(ReconStatus.SURPLUS, observe(wallet, "150.00", start.plus(61, ChronoUnit.MINUTES)).status)
            val alert = openAlerts(wallet).single()
            assertEquals(KIND_SURPLUS, alert.kind)
            assertEquals(AlertSeverity.WARNING, alert.severity)
            assertEquals(false to false, paused())

            // A match ends the run; a new surplus starts its grace period again.
            assertEquals(ReconStatus.MATCHED, observe(wallet, "100.00", start.plus(62, ChronoUnit.MINUTES)).status)
            observe(wallet, "150.00", start.plus(63, ChronoUnit.MINUTES))
            assertEquals(1, openAlerts(wallet).single().occurrences)
        }

        @Test
        fun `observations from the future, too old, negative or for a malformed wallet are refused`() {
            val wallet = wallet()
            val now = Instant.now()
            assertFailsWith<InvalidObservationException> { observeAt(wallet, "1.00", now.plus(2, ChronoUnit.MINUTES), now) }
            assertFailsWith<InvalidObservationException> { observeAt(wallet, "1.00", now.minus(31, ChronoUnit.MINUTES), now) }
            assertFailsWith<InvalidObservationException> { observeAt(wallet, "-1.00", now, now) }
            assertFailsWith<IllegalArgumentException> { observeAt("Main Wallet", "1.00", now, now) }
            assertNull(recon.latestObservation(wallet))
        }

        private fun observeAt(
            wallet: String,
            balance: String,
            at: Instant,
            asOf: Instant,
        ) = recon.record(wallet, m(balance), at, BalanceSource.OPERATOR, "user:operator-maker", asOf)

        @Test
        fun `the database recomputes every result and keeps the history append-only`() {
            val wallet = wallet()
            deposit(wallet, "100.00")
            Thread.sleep(5)
            val result = observe(wallet, "100.00")

            fun insert(
                status: String,
                observed: Long?,
                difference: Long?,
            ) = jdbc
                .sql(
                    """
                    INSERT INTO wallet_reconciliations (wallet, trigger, status, observation_id, observed, ledger_cash, in_flight, difference, run_at)
                    VALUES (:wallet, 'SCHEDULE', :status, :observation, :observed, 10000, 0, :difference, now())
                    """.trimIndent(),
                ).param("wallet", wallet)
                .param("status", status)
                .param("observation", result.observationId)
                .param("observed", observed)
                .param("difference", difference)
                .update()

            assertFails("a shortfall cannot be recorded as a match") { insert("MATCHED", 5_000, 0) }
            assertFails("the difference must be the real one") { insert("SHORTFALL", 5_000, -1) }
            assertFails("a stale result carries no numbers") { insert("STALE", 10_000, 0) }
            assertEquals(1, insert("SHORTFALL", 5_000, -5_000))

            assertFails { jdbc.sql("UPDATE wallet_reconciliations SET status = 'MATCHED' WHERE id = :id").param("id", result.id).update() }
            assertFails { jdbc.sql("DELETE FROM wallet_reconciliations WHERE id = :id").param("id", result.id).update() }
            assertFails { jdbc.sql("UPDATE wallet_balance_observations SET balance = 1 WHERE wallet = :w").param("w", wallet).update() }
            assertFails { jdbc.sql("DELETE FROM wallet_balance_observations WHERE wallet = :w").param("w", wallet).update() }
        }

        @Test
        fun `an alert is acknowledged once and never deleted`() {
            val wallet = wallet()
            val alert = alerts.raise("TEST_ALERT", wallet, AlertSeverity.WARNING, "test", actor = "system:test")
            alerts.acknowledge(alert.id, checker, "seen")
            assertFails { alerts.acknowledge(alert.id, maker, "again") }
            assertFails { jdbc.sql("UPDATE ops_alerts SET note = 'changed' WHERE id = :id").param("id", alert.id).update() }
            assertFails { jdbc.sql("DELETE FROM ops_alerts WHERE id = :id").param("id", alert.id).update() }
            assertNotEquals(alert.id, alerts.raise("TEST_ALERT", wallet, AlertSeverity.WARNING, "again", actor = "system:test").id)
        }

        @Test
        fun `a settled payout reconciles the configured wallet once it has committed`() {
            assertEquals(listOf("recon-main"), recon.wallets)
            assertEquals(ReconStatus.MATCHED, observe("recon-main", "0.00").status)
            tx.executeWithoutResult { events.publishEvent(PayoutSettled(Ids.newId(), "simulated", IntentStatus.SUCCEEDED)) }
            val latest = assertNotNull(recon.latest("recon-main"))
            assertEquals(ReconTrigger.PAYOUT, latest.trigger)
            assertEquals(ReconStatus.MATCHED, latest.status)
        }
    }
