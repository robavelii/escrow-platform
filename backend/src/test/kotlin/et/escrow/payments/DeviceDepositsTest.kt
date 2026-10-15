package et.escrow.payments

import et.escrow.TestcontainersConfiguration
import et.escrow.escrow.EscrowService
import et.escrow.escrow.EscrowState
import et.escrow.escrow.EscrowView
import et.escrow.escrow.FeePayer
import et.escrow.escrow.NewAgreement
import et.escrow.escrow.Party
import et.escrow.ledger.LedgerService
import et.escrow.ops.Alerts
import et.escrow.shared.Ids
import et.escrow.shared.Money
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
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
        "payments.device-deposits.enabled=false",
        "payments.telebirr.wallet-id=devtest",
        "payments.telebirr.wallet-msisdn=251900000001",
        "payments.telebirr.wallet-name=Test Escrow Wallet",
        "recon.enabled=false",
    ],
)
@Import(TestcontainersConfiguration::class, ScriptedVerifierConfiguration::class)
class DeviceDepositsTest
    @Autowired
    constructor(
        private val deposits: DeviceDeposits,
        private val events: TelebirrDeviceEvents,
        private val claims: DepositClaims,
        private val verifier: ScriptedVerifier,
        private val escrows: EscrowService,
        private val ledger: LedgerService,
        private val alerts: Alerts,
        private val jdbc: JdbcClient,
    ) {
        private val tag = Ids.newId().toString().takeLast(12)
        private val buyer = "user:buyer-$tag"

        /** A phone of our own: its SMS and balance checks form windows no other test shares. */
        private val device = UUID.randomUUID()
        private val source = "device:$device"

        /** A Telebirr number no other test uses, so a sender never fits another test's escrow. */
        private fun phone() = "09" + (1..8).map { Random.nextInt(10) }.joinToString("")

        private val buyerPhone = phone()

        private fun txn(): String {
            val chars = ('A'..'Z') + ('0'..'9')
            return "DE" + (1..7).map { chars.random() }.joinToString("") + Random.nextInt(10)
        }

        /** A deposit no other test is likely to use, so its unique amounts are this test's alone. Within the limits. */
        private fun deposit() = Money.ofCentimes(Random.nextLong(100_000, 2_000_000))

        private fun awaiting(
            amount: Money = deposit(),
            refund: String? = "telebirr:$buyerPhone",
        ): EscrowView {
            val escrow =
                escrows.create(
                    NewAgreement(
                        buyerId = buyer,
                        sellerId = "user:seller-$tag",
                        amount = amount,
                        feeBasisPoints = 0,
                        feePayer = FeePayer.SELLER,
                        description = "Device deposit",
                        deliveryDeadline = Instant.now().plus(3, ChronoUnit.DAYS),
                        inspectionHours = 48,
                        termsVersion = "2026-10-v1",
                        payoutDestination = "telebirr:0911000000",
                        refundDestination = refund,
                    ),
                    buyer,
                )
            escrows.accept(escrow.id, Party.BUYER, buyer)
            return escrows.accept(escrow.id, Party.SELLER, "user:seller-$tag")
        }

        private var balance = Money.ofBirr(100_000)

        /** A `*127#` balance check reported by [device]. */
        private fun balanceCheck(
            value: Money = balance,
            by: String = source,
        ): UUID {
            val id = Ids.newId()
            jdbc
                .sql(
                    """
                    INSERT INTO wallet_balance_observations (id, wallet, balance, observed_at, source, observed_by)
                    VALUES (:id, 'devtest', :balance, now(), 'DEVICE_USSD', :by)
                    """.trimIndent(),
                ).param("id", id)
                .param("balance", value.centimes)
                .param("by", by)
                .update()
            // Each check is a moment of its own: the window logic compares when things reached us.
            Thread.sleep(5)
            return id
        }

        /** The phone receives a credit SMS and reports it; returns the inbox event, queued for the matcher. */
        private fun credit(
            amount: Money,
            txn: String = txn(),
            from: String = buyerPhone,
            reporter: UUID = device,
            written: Instant = Instant.now(),
        ): UUID {
            val masked = "2519****" + from.takeLast(4)
            val time = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss").format(written.atOffset(ZoneOffset.ofHours(3)))
            val body =
                "Dear Escrow \nYou have received ETB ${amount.toPlainString()} from Test Buyer($masked)  on $time. " +
                    "Your transaction number is $txn. Your current E-Money Account balance is ETB 1.00.\n" +
                    "Thank you for using telebirr\nEthio telecom"
            val receipt = events.receiveSms(DeviceSmsReport(reporter, txn, "127", Instant.now(), body, false, "BROADCAST"))
            assertNotEquals("IGNORED", receipt.status)
            val id =
                jdbc
                    .sql("SELECT id FROM event_inbox WHERE source = :source AND dedupe_key = :key")
                    .param("source", "device:$reporter")
                    .param("key", txn)
                    .query(UUID::class.java)
                    .single()
            deposits.register(id)
            Thread.sleep(5)
            return id
        }

        /** Money actually arriving in the wallet. */
        private fun arrives(amount: Money) {
            balance += amount
        }

        private fun status(event: UUID) = deposits.find(event)!!.status

        private fun journal(
            key: String,
            account: String,
        ): Money =
            Money.ofCentimes(
                jdbc
                    .sql(
                        """
                        SELECT coalesce(sum(CASE e.side WHEN 'DEBIT' THEN e.amount ELSE -e.amount END), 0)::bigint
                        FROM ledger_entries e JOIN ledger_transactions t ON t.id = e.transaction_id
                        JOIN ledger_accounts a ON a.id = e.account_id
                        WHERE t.idempotency_key = :key AND a.code = :account
                        """.trimIndent(),
                    ).param("key", key)
                    .param("account", account)
                    .query(Long::class.java)
                    .single(),
            )

        private fun receipt(txn: String): String? =
            jdbc
                .sql("SELECT allocation FROM telebirr_receipts WHERE transaction_id = :t")
                .param("t", txn)
                .query(String::class.java)
                .optional()
                .orElse(null)

        private fun later(minutes: Long) = Instant.now().plus(minutes, ChronoUnit.MINUTES)

        @Test
        fun `each waiting escrow gets its own unique amount, just under its deposit`() {
            val amount = deposit()
            val one = awaiting(amount)
            val two = awaiting(amount)
            val first = deposits.instructions(one.id)
            assertEquals(first, deposits.instructions(one.id), "asking again gives the same amount")
            val second = deposits.instructions(two.id)
            assertNotEquals(first.amount, second.amount)
            for (given in listOf(first, second)) {
                assertTrue(given.amount < amount && amount - given.amount <= Money.ofCentimes(DeviceDeposits.MAX_OFFSET))
                assertEquals(buyerPhone, given.fromMsisdn)
                assertEquals("0900000001", given.walletMsisdn)
            }
            // 99 waiting escrows exhaust the centimes of one deposit.
            repeat(97) { deposits.instructions(awaiting(amount).id) }
            assertFailsWith<DeviceDepositUnavailableException> { deposits.instructions(awaiting(amount).id) }

            assertFailsWith<DeviceDepositUnavailableException>(
                "the buyer's number is needed",
            ) { deposits.instructions(awaiting(refund = null).id) }
            val expired = awaiting()
            escrows.expireDeposit(expired.id, "system:timers")
            assertFailsWith<DeviceDepositUnavailableException> { deposits.instructions(expired.id) }
        }

        @Test
        fun `an amount stays reserved after its escrow closes, so a late payment cannot fund a new escrow`() {
            val amount = deposit()
            val old = awaiting(amount)
            val oldAmount = deposits.instructions(old.id).amount
            escrows.expireDeposit(old.id, "system:timers")
            val fresh = (1..98).map { deposits.instructions(awaiting(amount).id).amount }
            assertTrue(oldAmount !in fresh, "the expired escrow's amount is never handed out again within the quarantine")
            assertFailsWith<DeviceDepositUnavailableException> { deposits.instructions(awaiting(amount).id) }
        }

        @Test
        fun `a credit confirmed by the balance delta, with its unique amount and the buyer's number, funds the escrow`() {
            val escrow = awaiting()
            val given = deposits.instructions(escrow.id)
            val txn = txn()
            val before = balanceCheck()
            arrives(given.amount)
            val event = credit(given.amount, txn)
            deposits.processDue()
            assertEquals(CreditStatus.PENDING, status(event), "waiting for the balance check after it")
            val after = balanceCheck()
            deposits.processDue(asOf = later(1)) // rechecked shortly after

            val credit = deposits.find(event)!!
            assertEquals(CreditStatus.FUNDED, credit.status, credit.reason)
            assertEquals(escrow.id, credit.escrowId)
            assertEquals(EscrowState.FUNDED, escrows.find(escrow.id).state)
            val deposit = escrow.settlement.deposit
            assertEquals(deposit, ledger.balance(EscrowService.buyerHeld(escrow.id)), "the buyer is credited the whole deposit")
            val key = "escrow:${escrow.id}:DEPOSIT_CONFIRMED"
            assertEquals(given.amount, journal(key, "asset:provider:telebirr:devtest"), "the wallet received the unique amount")
            assertEquals(deposit - given.amount, journal(key, "expense:deposit_matching:telebirr:devtest"), "the platform covers the rest")
            assertEquals("ESCROW", receipt(txn))
            val observations =
                jdbc
                    .sql("SELECT before_observation, after_observation FROM device_credits WHERE inbox_event_id = :id")
                    .param("id", event)
                    .query { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getObject(2, UUID::class.java) }
                    .single()
            assertEquals(before to after, observations)
            // The amount is released: the escrow no longer waits.
            assertFailsWith<DeviceDepositUnavailableException> { deposits.instructions(escrow.id) }
            assertEquals(emptyList(), ledger.auditBalances())
        }

        @Test
        @Tag("security")
        fun `a spoofed SMS without a balance increase never funds and alerts an operator`() {
            val escrow = awaiting()
            val given = deposits.instructions(escrow.id)
            val txn = txn()
            balanceCheck()
            val event = credit(given.amount, txn)
            balanceCheck() // unchanged: the money never came
            deposits.processDue()

            assertEquals(CreditStatus.UNCORROBORATED, status(event))
            assertEquals(EscrowState.AWAITING_DEPOSIT, escrows.find(escrow.id).state, "the escrow is untouched")
            assertNull(receipt(txn), "nothing is recorded in the ledger")
            assertTrue(alerts.open().any { it.kind == DeviceDeposits.KIND_UNCORROBORATED && it.subject == event.toString() })
        }

        @Test
        @Tag("security")
        fun `a spoofed SMS beside a genuine credit stops both from funding automatically`() {
            val genuine = awaiting()
            val target = awaiting()
            val genuineAmount = deposits.instructions(genuine.id).amount
            val targetAmount = deposits.instructions(target.id).amount
            balanceCheck()
            arrives(genuineAmount)
            val real = credit(genuineAmount)
            val spoof = credit(targetAmount)
            balanceCheck()
            deposits.processDue()

            assertEquals(CreditStatus.UNCORROBORATED, status(real))
            assertEquals(CreditStatus.UNCORROBORATED, status(spoof))
            assertEquals(EscrowState.AWAITING_DEPOSIT, escrows.find(genuine.id).state)
            assertEquals(EscrowState.AWAITING_DEPOSIT, escrows.find(target.id).state)
        }

        @Test
        fun `two genuine credits between the same balance checks both fund`() {
            val one = awaiting()
            val two = awaiting(refund = "telebirr:${phone()}")
            val oneAmount = deposits.instructions(one.id).amount
            val twoGiven = deposits.instructions(two.id)
            balanceCheck()
            arrives(oneAmount)
            arrives(twoGiven.amount)
            val first = credit(oneAmount)
            val second = credit(twoGiven.amount, from = twoGiven.fromMsisdn)
            balanceCheck()
            deposits.processDue()

            assertEquals(CreditStatus.FUNDED, status(first))
            assertEquals(CreditStatus.FUNDED, status(second))
            assertEquals(EscrowState.FUNDED, escrows.find(one.id).state)
            assertEquals(EscrowState.FUNDED, escrows.find(two.id).state)
        }

        @Test
        fun `a balance rise confirms only the credits of its own window`() {
            val one = awaiting()
            val two = awaiting(refund = "telebirr:${phone()}")
            val oneAmount = deposits.instructions(one.id).amount
            val twoGiven = deposits.instructions(two.id)
            balanceCheck()
            arrives(oneAmount)
            val first = credit(oneAmount)
            balanceCheck()
            // The second SMS comes in the next window, but no new money does.
            val second = credit(twoGiven.amount, from = twoGiven.fromMsisdn)
            balanceCheck()
            deposits.processDue()

            assertEquals(CreditStatus.FUNDED, status(first))
            assertEquals(CreditStatus.UNCORROBORATED, status(second))
            assertEquals(EscrowState.AWAITING_DEPOSIT, escrows.find(two.id).state)
        }

        @Test
        fun `without balance checks around it, a credit waits and then is not confirmed`() {
            val escrow = awaiting()
            val given = deposits.instructions(escrow.id)
            val event = credit(given.amount)
            deposits.processDue()
            assertEquals(CreditStatus.PENDING, status(event))
            deposits.processDue(asOf = later(16))
            assertEquals(CreditStatus.UNCORROBORATED, status(event))

            // A check only after the SMS is not enough either: nothing shows the balance before the money came.
            val other = awaiting(refund = "telebirr:${phone()}")
            val otherGiven = deposits.instructions(other.id)
            val otherPhone = UUID.randomUUID()
            val second = credit(otherGiven.amount, from = otherGiven.fromMsisdn, reporter = otherPhone)
            arrives(otherGiven.amount)
            balanceCheck(by = "device:$otherPhone")
            deposits.processDue()
            assertEquals(CreditStatus.UNCORROBORATED, status(second))
            assertEquals(EscrowState.AWAITING_DEPOSIT, escrows.find(other.id).state)
        }

        @Test
        fun `a wrong amount from the buyer is recorded as unallocated and the escrow goes to review`() {
            val escrow = awaiting()
            deposits.instructions(escrow.id)
            val sent = escrow.settlement.deposit // the round amount, not the unique one
            val txn = txn()
            balanceCheck()
            arrives(sent)
            val event = credit(sent, txn)
            balanceCheck()
            deposits.processDue()

            assertEquals(CreditStatus.UNALLOCATED, status(event))
            assertEquals("UNALLOCATED", receipt(txn))
            assertEquals(sent, journal("telebirr:receipt:$txn", "asset:provider:telebirr:devtest"))
            assertEquals(-sent, journal("telebirr:receipt:$txn", "liability:unallocated_receipts:telebirr:devtest"))
            assertEquals(EscrowState.DEPOSIT_REVIEW, escrows.find(escrow.id).state)
            assertTrue(alerts.open().any { it.kind == DeviceDeposits.KIND_UNALLOCATED && it.subject == txn })
        }

        @Test
        @Tag("security")
        fun `the right amount from someone else's number does not fund`() {
            val escrow = awaiting()
            val given = deposits.instructions(escrow.id)
            balanceCheck()
            arrives(given.amount)
            val event = credit(given.amount, from = phone())
            balanceCheck()
            deposits.processDue()

            assertEquals(CreditStatus.UNALLOCATED, status(event))
            assertEquals("the transfer is not from the buyer's number", deposits.find(event)!!.reason)
            assertEquals(EscrowState.DEPOSIT_REVIEW, escrows.find(escrow.id).state)
            assertEquals(Money.ZERO, ledger.balance(EscrowService.buyerHeld(escrow.id)))
        }

        @Test
        fun `a credit for an escrow that already expired is recorded as unallocated`() {
            val escrow = awaiting()
            val given = deposits.instructions(escrow.id)
            escrows.expireDeposit(escrow.id, "system:timers")
            balanceCheck()
            arrives(given.amount)
            val event = credit(given.amount)
            balanceCheck()
            deposits.processDue()

            assertEquals(CreditStatus.UNALLOCATED, status(event))
            assertEquals(EscrowState.EXPIRED, escrows.find(escrow.id).state)
        }

        @Test
        fun `the same transaction reported twice is recorded once`() {
            val escrow = awaiting()
            val given = deposits.instructions(escrow.id)
            val txn = txn()
            balanceCheck()
            arrives(given.amount)
            val first = credit(given.amount, txn)
            balanceCheck()
            deposits.processDue()
            assertEquals(CreditStatus.FUNDED, status(first))

            // The same SMS reported by a second phone on the same wallet.
            val other = UUID.randomUUID()
            balanceCheck(by = "device:$other")
            val second = credit(given.amount, txn, reporter = other)
            balanceCheck(by = "device:$other")
            deposits.processDue()
            assertEquals(CreditStatus.DUPLICATE, status(second))
            val fundings =
                jdbc
                    .sql("SELECT count(*) FROM ledger_transactions WHERE escrow_id = :id AND kind = 'DEPOSIT_CONFIRMED'")
                    .param("id", escrow.id)
                    .query(Long::class.java)
                    .single()
            assertEquals(1, fundings)
        }

        @Test
        fun `a verified reference plus the device's balance delta funds at any amount`() {
            val deposit = Money.parse("25000.00") // far above the verify-only cap
            val escrow = awaiting(deposit)
            val txn = txn()
            verifier.script(txn, verified(deposit))
            val claim = claims.submit(escrow.id, txn, buyer).claimId!!
            claims.processDue()
            assertEquals(ClaimStatus.PENDING, claims.find(claim).status, "waiting for the device")

            balanceCheck()
            arrives(deposit)
            val event = credit(deposit, txn)
            balanceCheck()
            deposits.processDue()
            assertEquals(CreditStatus.UNALLOCATED, status(event))
            assertEquals(EscrowState.AWAITING_DEPOSIT, escrows.find(escrow.id).state, "left for the claim, not sent to review")
            assertTrue(alerts.open().none { it.kind == DeviceDeposits.KIND_UNALLOCATED && it.subject == txn }, "no alert: a claim takes it")

            claims.processDue() // the device brought the claim forward
            val decided = claims.find(claim)
            assertEquals(ClaimStatus.ACCEPTED, decided.status)
            assertEquals("funded_corroborated", decided.decision)
            assertEquals(EscrowState.FUNDED, escrows.find(escrow.id).state)
            assertEquals("ESCROW", receipt(txn))
            assertEquals(deposit, ledger.balance(EscrowService.buyerHeld(escrow.id)))
            assertEquals(
                deposit,
                journal("escrow:${escrow.id}:DEPOSIT_CONFIRMED", "liability:unallocated_receipts:telebirr:devtest"),
                "allocated from the unallocated receipt, not counted as cash twice",
            )
            assertEquals(Money.ZERO, journal("escrow:${escrow.id}:DEPOSIT_CONFIRMED", "asset:provider:telebirr:devtest"))
        }

        @Test
        fun `a reference that funded first makes the device's SMS of it a duplicate`() {
            val deposit = Money.parse("1500.00")
            val escrow = awaiting(deposit)
            val txn = txn()
            verifier.script(txn, verified(deposit))
            val claim = claims.submit(escrow.id, txn, buyer).claimId!!
            claims.processDue()
            assertEquals(ClaimStatus.ACCEPTED, claims.find(claim).status)

            balanceCheck()
            arrives(deposit)
            val event = credit(deposit, txn)
            balanceCheck()
            deposits.processDue()
            assertEquals(CreditStatus.DUPLICATE, status(event))
            assertNull(
                jdbc
                    .sql("SELECT id FROM ledger_transactions WHERE idempotency_key = :k")
                    .param("k", "telebirr:receipt:$txn")
                    .query(UUID::class.java)
                    .optional()
                    .orElse(null),
            )
        }

        @Test
        fun `a credit SMS without a transaction number is never recorded`() {
            val body = "Dear Escrow You have received ETB 1,000.00 from Test Buyer(2519****1234) on 13/10/2026 10:00:00. Thank you"
            events.receiveSms(DeviceSmsReport(device, "x", "127", Instant.now(), body, false, "BROADCAST"))
            val id =
                jdbc
                    .sql("SELECT id FROM event_inbox WHERE source = :s AND event_type = 'telebirr.sms.credit'")
                    .param("s", source)
                    .query(UUID::class.java)
                    .single()
            deposits.register(id)
            deposits.processDue()
            assertEquals(CreditStatus.UNREADABLE, status(id))
            assertTrue(alerts.open().any { it.kind == DeviceDeposits.KIND_NO_TRANSACTION && it.subject == id.toString() })
        }

        @Test
        fun `the database keeps amounts unique, receipts recorded once, and decisions final`() {
            val escrow = awaiting()
            val given = deposits.instructions(escrow.id)
            val other = awaiting()
            assertFails("an unreleased amount is unique on the wallet") {
                jdbc
                    .sql(
                        """
                        INSERT INTO device_deposit_amounts (id, escrow_id, wallet, deposit, amount, buyer_msisdn)
                        VALUES (:id, :escrow, 'devtest', :deposit, :amount, '0911111111')
                        """.trimIndent(),
                    ).param("id", Ids.newId())
                    .param("escrow", other.id)
                    .param("deposit", given.deposit.centimes)
                    .param("amount", given.amount.centimes)
                    .update()
            }
            assertFails("amounts are never deleted") {
                jdbc.sql("DELETE FROM device_deposit_amounts WHERE escrow_id = :id").param("id", escrow.id).update()
            }

            balanceCheck()
            arrives(given.amount)
            val txn = txn()
            val event = credit(given.amount, txn)
            balanceCheck()
            deposits.processDue()
            assertEquals(CreditStatus.FUNDED, status(event))
            assertFails("a decided credit never changes") {
                jdbc
                    .sql("UPDATE device_credits SET status = 'PENDING', version = version + 1 WHERE inbox_event_id = :id")
                    .param("id", event)
                    .update()
            }
            assertFails("an allocated receipt never moves") {
                jdbc
                    .sql("UPDATE telebirr_receipts SET allocation = 'UNALLOCATED', escrow_id = NULL WHERE transaction_id = :t")
                    .param("t", txn)
                    .update()
            }
            assertFails("a released amount is not released again") {
                jdbc
                    .sql("UPDATE device_deposit_amounts SET release_reason = 'CLOSED' WHERE escrow_id = :id")
                    .param("id", escrow.id)
                    .update()
            }
            assertFails("receipts are never deleted") {
                jdbc.sql("DELETE FROM telebirr_receipts WHERE transaction_id = :t").param("t", txn).update()
            }
        }

        @Test
        @Tag("security")
        fun `random arrivals and spoofs never fund an escrow without its money`() {
            repeat(10) { scenario ->
                val random = Random(scenario)
                val inPlay = List(3) { awaiting(refund = "telebirr:${phone()}") }
                val given = inPlay.map { deposits.instructions(it.id) }
                val really = mutableSetOf<UUID>()
                balanceCheck()
                repeat(4) {
                    val pick = random.nextInt(3)
                    val genuine = random.nextBoolean()
                    if (genuine) {
                        arrives(given[pick].amount)
                        really += inPlay[pick].id
                    }
                    credit(given[pick].amount, from = given[pick].fromMsisdn)
                    if (random.nextInt(3) == 0) balanceCheck()
                }
                balanceCheck()
                deposits.processDue(asOf = later(20), batchSize = 200)
                for (escrow in inPlay) {
                    if (escrows.find(escrow.id).state == EscrowState.FUNDED) {
                        assertTrue(escrow.id in really, "scenario $scenario: funded without its money arriving")
                    }
                }
            }
            assertEquals(emptyList(), ledger.auditBalances())
        }

        private fun verified(amount: Money): (VerificationRequest) -> VerificationOutcome =
            { request ->
                VerificationOutcome.Verified(
                    ReferenceEvidence(
                        "telebirr",
                        request.reference,
                        amount,
                        "2519****0001",
                        "Test Escrow Wallet",
                        "Test Buyer",
                        Instant.now(),
                        true,
                        SettlementMatch(matched = true, ambiguous = false),
                        "{}",
                    ),
                )
            }
    }
