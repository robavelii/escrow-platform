package et.escrow.payments

import et.escrow.TestcontainersConfiguration
import et.escrow.api.AdminEndpoints
import et.escrow.ledger.AccountCode
import et.escrow.ledger.JournalRequest
import et.escrow.ledger.LedgerService
import et.escrow.ledger.Posting
import et.escrow.ops.Alerts
import et.escrow.ops.Approvals
import et.escrow.ops.SystemFlags
import et.escrow.shared.Money
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.io.File
import java.util.UUID
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Returning unallocated receipts to their payer (RETURN_RECEIPT): one wallet's provider pays them back, once. */
@SpringBootTest(
    properties = [
        "audit.anchors.enabled=false",
        "ledger.snapshots.enabled=false",
        "escrow.timers.enabled=false",
        "payments.simulated.enabled=true",
        "payments.payouts.enabled=false",
        "payments.resolver.enabled=false",
        "payments.inbox.enabled=false",
        "payments.deposit-claims.enabled=false",
        "payments.device-deposits.enabled=false",
        "payments.payout-verification.enabled=false",
        "recon.enabled=false",
    ],
)
@Import(TestcontainersConfiguration::class, ReceiptReturnsTest.WalletProvider::class)
class ReceiptReturnsTest
    @Autowired
    constructor(
        private val approvals: Approvals,
        private val receipts: TelebirrReceipts,
        private val intents: PaymentIntents,
        private val worker: PayoutWorker,
        private val ledger: LedgerService,
        private val alerts: Alerts,
        private val flags: SystemFlags,
        private val jdbc: JdbcClient,
        private val tx: TransactionTemplate,
        private val admin: AdminEndpoints,
    ) {
        private val maker = "user:maker-${UUID.randomUUID()}"
        private val checker = "user:checker-${UUID.randomUUID()}"

        @Test
        fun `two operators return a receipt whole to its payer, from the wallet it came into`() {
            val (cash, held) = balances()
            val flying = inFlight()
            val txn = unallocated(Money.parse("400.00"))
            val payer = number()

            val intent = returned(txn, payer)
            assertEquals(IntentStatus.PENDING, intent.status)
            assertEquals(ReceiptAllocation.RETURN, receipt(txn).allocation)
            assertEquals(Money.parse("400.00"), intent.amount)
            assertEquals("telebirr:$WALLET", intent.provider)
            assertEquals(PayoutDestination("telebirr:$payer"), intent.destination)

            assertEquals(IntentStatus.SUCCEEDED, payNext())
            assertEquals(cash, balances().first, "the money left the wallet's cash")
            assertEquals(held, balances().second, "and its unallocated receipts")
            assertEquals(flying, inFlight(), "nothing left in flight")
            assertEquals(ReceiptAllocation.RETURN, receipt(txn).allocation, "returned for good")
            val listed =
                admin
                    .listReturns()
                    .body!!
                    .items
                    .single { it.intentId == intent.id }
            assertEquals(txn, listed.transactionId)
            assertEquals(payer.take(2) + "******" + payer.takeLast(2), listed.destination, "the payer's number is masked")
            assertEquals("SUCCEEDED", listed.status.value)
            assertTrue(
                admin
                    .listUnknownPayouts()
                    .body!!
                    .items
                    .none { it.intentId == intent.id },
                "returns are not escrow payouts",
            )
            assertFails("a returned receipt is never returned again") { request(txn, payer) }
            assertTrue(violations().isEmpty(), violations().joinToString("\n"))
        }

        @Test
        fun `a return is refused unless the receipt is unallocated, the number valid, and its wallet can pay`() {
            val txn = unallocated(Money.parse("10.00"))
            assertFails("evidence is required") {
                approvals.request(
                    "RETURN_RECEIPT",
                    mapOf(
                        "transactionId" to txn,
                        "destination" to number(),
                    ),
                    "x",
                    maker,
                )
            }
            assertFails("a Telebirr number") { request(txn, "12345") }
            assertFails("an unknown receipt") { request("NOSUCH" + Random.nextInt(1000, 9999), number()) }
            assertFails("a wallet no provider pays from") { request(unallocated(Money.parse("10.00"), wallet = "nopay"), number()) }
            val allocated =
                "AL" +
                    UUID
                        .randomUUID()
                        .toString()
                        .replace("-", "")
                        .take(8)
                        .uppercase()
            tx.executeWithoutResult { check(receipts.claim(allocated, WALLET, Money.parse("10.00"), ReceiptSource.DEVICE, null)) }
            jdbc.sql("UPDATE telebirr_receipts SET allocation = 'RETURN' WHERE transaction_id = :t").param("t", allocated).let { update ->
                assertFails("the database refuses a receipt marked RETURN without its return") { update.update() }
            }
        }

        @Test
        fun `a return the provider refuses puts the money back in the unallocated queue, and operators are told`() {
            val (cash, held) = balances()
            val txn = unallocated(Money.parse("250.00"))
            val payer = number()
            RESULTS[payer] = ProviderResult(ProviderStatus.FAILED, detail = "recipient not registered")
            returned(txn, payer)

            assertEquals(IntentStatus.FAILED, payNext())
            assertEquals(ReceiptAllocation.UNALLOCATED, receipt(txn).allocation)
            assertEquals(cash + Money.parse("250.00"), balances().first)
            assertEquals(held + Money.parse("250.00"), balances().second, "unallocated again")
            assertNotNull(alerts.open().find { it.kind == ReceiptReturns.KIND_RETURN_FAILED && it.subject == txn })

            val again = returned(txn, number())
            assertEquals(IntentStatus.PENDING, again.status, "operators can decide again")
            assertEquals(IntentStatus.SUCCEEDED, payNext())
            assertTrue(violations().isEmpty(), violations().joinToString("\n"))
        }

        @Test
        fun `an UNKNOWN return stays in flight until operators settle it, either way`() {
            val (cash, held) = balances()
            val flying = inFlight()
            val notPaid = unallocated(Money.parse("120.00"))
            val payerA = number()
            RESULTS[payerA] = null
            val a = returned(notPaid, payerA)
            assertEquals(IntentStatus.UNKNOWN, payNext())
            assertEquals(ReceiptAllocation.RETURN, receipt(notPaid).allocation)
            assertEquals(flying + Money.parse("120.00"), inFlight(), "the money is in flight while nobody knows")
            assertFails("nothing is returned twice") { request(notPaid, payerA) }
            assertTrue(violations().isEmpty(), violations().joinToString("\n"))

            approve("PAYOUT_NOT_EXECUTED", mapOf("intentId" to a.id.toString(), "evidence" to "no debit in the wallet history"))
            assertEquals(IntentStatus.FAILED, intents.find(a.id).status)
            assertEquals(ReceiptAllocation.UNALLOCATED, receipt(notPaid).allocation)
            assertEquals(held + Money.parse("120.00"), balances().second)

            val paid = unallocated(Money.parse("80.00"))
            val payerB = number()
            RESULTS[payerB] = null
            val b = returned(paid, payerB)
            assertEquals(IntentStatus.UNKNOWN, payNext())
            approve(
                "PAYOUT_EXECUTED",
                mapOf("intentId" to b.id.toString(), "providerReference" to "DE99RET001", "evidence" to "debit SMS on the phone"),
            )
            assertEquals(IntentStatus.SUCCEEDED, intents.find(b.id).status)
            assertEquals(cash + Money.parse("120.00"), balances().first, "only the receipt not returned is still in the wallet")
            assertEquals(flying, inFlight())
            assertTrue(violations().isEmpty(), violations().joinToString("\n"))
        }

        @Test
        fun `paused payouts return nothing`() {
            val txn = unallocated(Money.parse("30.00"))
            val intent = returned(txn, number())
            flags.pausePayouts("system:test", "test")
            try {
                assertNull(worker.prepareNextReturn())
                assertEquals(IntentStatus.PENDING, intents.find(intent.id).status)
            } finally {
                approve("SET_FLAG", mapOf("key" to "payouts_paused", "enabled" to false))
            }
            assertEquals(IntentStatus.SUCCEEDED, payNext())
        }

        private fun request(
            txn: String,
            payer: String,
        ) = approvals.request(
            "RETURN_RECEIPT",
            mapOf("transactionId" to txn, "destination" to payer, "evidence" to "the payer's Telebirr history shows the transfer"),
            "wrong amount; the buyer asked for it back",
            maker,
        )

        /** Requested by one operator, approved by another: the receipt's return, PENDING for the worker. */
        private fun returned(
            txn: String,
            payer: String,
        ): PaymentIntent {
            approvals.approve(request(txn, payer).id, checker)
            return assertNotNull(intents.liveReturn(txn))
        }

        private fun approve(
            action: String,
            payload: Map<String, Any?>,
        ) {
            approvals.approve(approvals.request(action, payload, "checked", maker).id, checker)
        }

        private fun payNext(): IntentStatus = worker.execute(assertNotNull(worker.prepareNextReturn()))

        private fun receipt(txn: String) = assertNotNull(receipts.find(txn))

        private fun balances() = ledger.balance(receipts.cash(WALLET)) to ledger.balance(receipts.unallocated(WALLET))

        private fun inFlight() = ledger.balance(AccountCode("clearing:payouts_in_flight:telebirr:$WALLET"))

        private fun number() = "09${Random.nextInt(10_000_000, 99_999_999)}"

        /** Money the device recorded that fits no escrow. */
        private fun unallocated(
            amount: Money,
            wallet: String = WALLET,
        ): String {
            val txn =
                "RT" +
                    UUID
                        .randomUUID()
                        .toString()
                        .replace("-", "")
                        .take(8)
                        .uppercase()
            tx.executeWithoutResult {
                check(receipts.claim(txn, wallet, amount, ReceiptSource.DEVICE, null))
                ledger.post(
                    JournalRequest(
                        "telebirr:receipt:$txn",
                        "UNALLOCATED_RECEIPT",
                        listOf(Posting.debit(receipts.cash(wallet), amount), Posting.credit(receipts.unallocated(wallet), amount)),
                    ),
                )
            }
            return txn
        }

        private fun violations(): List<String> =
            jdbc
                .sql(File("../drills/verify.sql").readText().trim().removeSuffix(";"))
                .query { rs, _ -> "${rs.getString(1)} ${rs.getString(2)}: ${rs.getString(3)}" }
                .list()

        /** The payment phone of wallet [WALLET], scripted per recipient: paid unless told otherwise; null throws. */
        @TestConfiguration
        class WalletProvider {
            @Bean
            fun walletProvider(): PaymentProvider =
                object : PaymentProvider {
                    override val name = "telebirr:$WALLET"
                    override val capabilities =
                        ProviderCapabilities(
                            setOf(ProviderOperation.PAYOUT),
                            setOf("telebirr"),
                            Money.parse("1.00"),
                            Money.parse("100000.00"),
                        )

                    override fun submitPayout(request: PayoutRequest): ProviderResult {
                        val number = request.destination.value.substringAfter(':')
                        if (RESULTS.containsKey(number)) {
                            return RESULTS[number] ?: throw IllegalStateException("the phone went offline mid-session")
                        }
                        return ProviderResult(ProviderStatus.SUCCEEDED, "DE" + Random.nextInt(10_000_000, 99_999_999))
                    }

                    override fun lookupPayout(reference: String) = ProviderResult(ProviderStatus.NOT_FOUND)
                }
        }

        companion object {
            const val WALLET = "retw"

            /** Scripted answers by recipient number; a null answer makes the call throw (the outcome is unknown). */
            val RESULTS: MutableMap<String, ProviderResult?> = java.util.Collections.synchronizedMap(HashMap())
        }
    }
