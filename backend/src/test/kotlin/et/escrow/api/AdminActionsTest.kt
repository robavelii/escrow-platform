package et.escrow.api

import et.escrow.TestcontainersConfiguration
import et.escrow.escrow.EscrowService
import et.escrow.escrow.EscrowState
import et.escrow.escrow.EscrowView
import et.escrow.escrow.FeePayer
import et.escrow.escrow.NewAgreement
import et.escrow.escrow.Party
import et.escrow.identity.TestTokens
import et.escrow.ledger.JournalRequest
import et.escrow.ledger.LedgerService
import et.escrow.ledger.Posting
import et.escrow.payments.IntentStatus
import et.escrow.payments.PaymentIntents
import et.escrow.payments.PaymentProviders
import et.escrow.payments.PayoutDestination
import et.escrow.payments.PayoutWorker
import et.escrow.payments.ReceiptAllocation
import et.escrow.payments.ReceiptSource
import et.escrow.payments.ReferenceEvidence
import et.escrow.payments.ReferenceVerifier
import et.escrow.payments.SettlementMatch
import et.escrow.payments.SimulatedMode
import et.escrow.payments.SimulatedProvider
import et.escrow.payments.TelebirrReceipts
import et.escrow.payments.VerificationOutcome
import et.escrow.payments.VerificationRequest
import et.escrow.shared.Money
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val ACCESS = "valid-access-assertion"

/** admin-api v1, part 2 (roadmap 4.4): operators resolve what the queues hold, two of them wherever money moves. */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "audit.anchors.enabled=false",
        "ledger.snapshots.enabled=false",
        "escrow.timers.enabled=false",
        "payments.simulated.enabled=true",
        "payments.inbox.enabled=false",
        "payments.payouts.enabled=false",
        "payments.resolver.enabled=false",
        "payments.deposit-claims.enabled=false",
        "payments.device-deposits.enabled=false",
        "payments.payout-verification.enabled=false",
        "recon.enabled=false",
        "payments.telebirr.wallet-id=main",
        "api.rate-limits.per-user-per-minute=10000",
        "api.rate-limits.per-address-per-minute=10000",
    ],
)
@Import(
    TestcontainersConfiguration::class,
    TestTokens.Configuration::class,
    AdminActionsTest.Access::class,
    AdminActionsTest.Verifier::class,
)
class AdminActionsTest
    @Autowired
    constructor(
        @Value("\${local.server.port}") private val port: Int,
        private val escrows: EscrowService,
        private val intents: PaymentIntents,
        private val providers: PaymentProviders,
        private val worker: PayoutWorker,
        private val receipts: TelebirrReceipts,
        private val ledger: LedgerService,
        private val jdbc: JdbcClient,
        private val tx: TransactionTemplate,
    ) {
        private val http = HttpClient.newHttpClient()
        private val json = JsonMapper()
        private val maker = TestTokens.operator()
        private val checker = TestTokens.operator()
        private val simulator = providers.get(SimulatedProvider.NAME) as SimulatedProvider

        @TestConfiguration(proxyBeanMethods = false)
        class Access {
            @Bean
            @Primary
            fun testAccessAssertions() = AccessAssertions { it == ACCESS }
        }

        /** Verify.ET as the tests see it: `QQ…` is queued first, `NV…` does not exist, anything else is a 1,000 ETB receipt. */
        @TestConfiguration(proxyBeanMethods = false)
        class Verifier {
            @Bean
            fun stubVerifier() =
                object : ReferenceVerifier {
                    override val name = "stub"

                    override fun supports(provider: String) = provider == "telebirr"

                    override fun verify(request: VerificationRequest): VerificationOutcome =
                        when {
                            request.reference.startsWith(
                                "QQ",
                            ) -> VerificationOutcome.Queued("req-${request.claimId}", Duration.ofSeconds(5))
                            request.reference.startsWith("NV") -> VerificationOutcome.NotVerified("no such transaction")
                            else -> verified(request)
                        }

                    override fun poll(
                        request: VerificationRequest,
                        requestId: String,
                    ): VerificationOutcome = verified(request)

                    private fun verified(request: VerificationRequest) =
                        VerificationOutcome.Verified(
                            ReferenceEvidence(
                                provider = "telebirr",
                                reference = request.reference,
                                amount = Money.parse("1000.00"),
                                receiverAccount = "2519****0002",
                                receiverName = "Escrow Wallet",
                                senderName = "Abebe Kebede",
                                transactionTime = Instant.parse("2026-10-15T09:30:00Z"),
                                firstConfirmation = false,
                                settlementMatch = SettlementMatch(matched = true, ambiguous = false),
                                rawRedacted = "{}",
                            ),
                        )
                }
        }

        private fun send(
            path: String,
            body: Any? = null,
            token: String = maker,
        ): HttpResponse<String> =
            http.send(
                HttpRequest
                    .newBuilder(URI("http://localhost:$port$path"))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer $token")
                    .header(CloudflareAccessFilter.HEADER, ACCESS)
                    .header("Idempotency-Key", UUID.randomUUID().toString())
                    .POST(
                        body?.let { HttpRequest.BodyPublishers.ofString(json.writeValueAsString(it)) }
                            ?: HttpRequest.BodyPublishers.noBody(),
                    ).build(),
                HttpResponse.BodyHandlers.ofString(),
            )

        private fun get(path: String): HttpResponse<String> =
            http.send(
                HttpRequest
                    .newBuilder(URI("http://localhost:$port$path"))
                    .header("Authorization", "Bearer $maker")
                    .header(CloudflareAccessFilter.HEADER, ACCESS)
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )

        private fun body(response: HttpResponse<String>): JsonNode = json.readTree(response.body())

        private fun problem(response: HttpResponse<String>) = body(response)["type"].asString().removePrefix("urn:escrow:problem:")

        private fun request(
            action: String,
            payload: Map<String, Any?>,
        ) = send("/admin/v1/approvals", mapOf("action" to action, "payload" to payload, "reason" to "checked the evidence"))

        /** Requests [action] and has the second operator approve it. */
        private fun approved(
            action: String,
            payload: Map<String, Any?>,
        ): HttpResponse<String> {
            val requested = request(action, payload)
            assertEquals(201, requested.statusCode(), requested.body())
            val id = body(requested)["id"].asString()
            assertEquals("same-operator", problem(send("/admin/v1/approvals/$id/approve")))
            return send("/admin/v1/approvals/$id/approve", token = checker)
        }

        private fun state(id: UUID) = escrows.find(id).state

        private fun waiting(payTo: String = "telebirr:09${Random.nextInt(10_000_000, 99_999_999)}"): EscrowView {
            val buyer = "user:${UUID.randomUUID()}"
            val seller = "user:${UUID.randomUUID()}"
            val escrow =
                escrows.create(
                    NewAgreement(
                        buyerId = buyer,
                        sellerId = seller,
                        amount = Money.parse("1000.00"),
                        feeBasisPoints = 100,
                        feePayer = FeePayer.SELLER,
                        description = "Admin actions",
                        deliveryDeadline = Instant.now().plus(3, ChronoUnit.DAYS),
                        inspectionHours = 48,
                        termsVersion = "test",
                        payoutDestination = payTo,
                        refundDestination = "telebirr:0922222222",
                    ),
                    buyer,
                )
            escrows.accept(escrow.id, Party.BUYER, buyer)
            return escrows.accept(escrow.id, Party.SELLER, seller)
        }

        private fun funded(payTo: String = "telebirr:09${Random.nextInt(10_000_000, 99_999_999)}"): EscrowView {
            val escrow = waiting(payTo)
            return escrows.confirmDeposit(escrow.id, SimulatedProvider.NAME, "SIM-IN-${escrow.id}", Money.parse("1000.00"), "system")
        }

        private fun txn() =
            "TX" +
                UUID
                    .randomUUID()
                    .toString()
                    .filter(Char::isLetterOrDigit)
                    .uppercase()
                    .take(8)

        /** Money the device saw arrive in [wallet] that fit no escrow. */
        private fun unallocated(
            wallet: String,
            amount: Money,
        ): String {
            val txn = txn()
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

        @Test
        fun `two operators resolve a dispute, and the escrow must still be disputed when the second approves`() {
            val escrow = funded()
            assertEquals(
                "invalid-approval",
                problem(
                    request(
                        "RESOLVE_DISPUTE",
                        mapOf(
                            "escrowId" to escrow.id.toString(),
                            "outcome" to "REFUND",
                        ),
                    ),
                ),
            )
            escrows.openDispute(escrow.id, escrow.buyerId, "the phone does not turn on")
            assertEquals(
                "invalid-approval",
                problem(
                    request(
                        "RESOLVE_DISPUTE",
                        mapOf(
                            "escrowId" to escrow.id.toString(),
                            "outcome" to "SPLIT",
                        ),
                    ),
                ),
            )

            val refunded = approved("RESOLVE_DISPUTE", mapOf("escrowId" to escrow.id.toString(), "outcome" to "REFUND"))
            assertEquals(200, refunded.statusCode(), refunded.body())
            assertEquals(EscrowState.REFUND_PENDING, state(escrow.id))

            // Requested while disputed, approved after the escrow moved on: nothing happens.
            val other = funded()
            escrows.openDispute(other.id, other.sellerId, "the buyer will not confirm")
            val stale = body(request("RESOLVE_DISPUTE", mapOf("escrowId" to other.id.toString(), "outcome" to "RELEASE")))["id"].asString()
            escrows.resolveDispute(other.id, "user:another-operator", releaseToSeller = false, note = "resolved elsewhere")
            val late = send("/admin/v1/approvals/$stale/approve", token = checker)
            assertEquals(409, late.statusCode(), late.body())
            assertEquals("approval-not-applicable", problem(late))
            assertEquals(EscrowState.REFUND_PENDING, state(other.id))
            assertEquals(
                "CANCELLED",
                body(send("/admin/v1/approvals/$stale/cancel"))["status"].asString(),
                "still pending, so it can be cancelled",
            )
        }

        @Test
        fun `an UNKNOWN payout is settled as paid only with the provider's reference and a second operator`() {
            val payTo = "telebirr:09${Random.nextInt(10_000_000, 99_999_999)}"
            simulator.script(PayoutDestination(payTo), SimulatedMode.TIMEOUT)
            val escrow = funded(payTo)
            escrows.confirmReceipt(escrow.id, escrow.buyerId)
            worker.run()
            val unknown = intents.forEscrow(escrow.id).single()
            assertEquals(IntentStatus.UNKNOWN, unknown.status)

            assertEquals(
                "invalid-approval",
                problem(
                    request(
                        "PAYOUT_EXECUTED",
                        mapOf(
                            "intentId" to unknown.id.toString(),
                            "providerReference" to "bad ref",
                            "evidence" to "x",
                        ),
                    ),
                ),
            )
            val paid =
                approved(
                    "PAYOUT_EXECUTED",
                    mapOf(
                        "intentId" to unknown.id.toString(),
                        "providerReference" to "DE9PAID001",
                        "evidence" to "Telebirr history shows it",
                    ),
                )
            assertEquals(200, paid.statusCode(), paid.body())
            assertEquals(IntentStatus.SUCCEEDED, intents.find(unknown.id).status)
            assertEquals("DE9PAID001", intents.find(unknown.id).providerReference)
            assertEquals(EscrowState.RELEASED, state(escrow.id))
            assertEquals(
                "invalid-approval",
                problem(
                    request(
                        "PAYOUT_EXECUTED",
                        mapOf(
                            "intentId" to unknown.id.toString(),
                            "providerReference" to "DE9PAID001",
                            "evidence" to "again",
                        ),
                    ),
                ),
                "only an UNKNOWN payout",
            )
        }

        @Test
        fun `an unallocated receipt funds the escrow it was meant for`() {
            val wallet = "w" + UUID.randomUUID().toString().take(8)
            val escrow = waiting()
            escrows.flagDepositMismatch(escrow.id, "system:test", "a credit fit no escrow")

            val short = unallocated(wallet, Money.parse("900.00"))
            assertEquals(
                "invalid-approval",
                problem(
                    request(
                        "ALLOCATE_RECEIPT",
                        mapOf(
                            "transactionId" to short,
                            "escrowId" to escrow.id.toString(),
                        ),
                    ),
                ),
            )

            val exact = unallocated(wallet, Money.parse("1000.00"))
            val allocated = approved("ALLOCATE_RECEIPT", mapOf("transactionId" to exact, "escrowId" to escrow.id.toString()))
            assertEquals(200, allocated.statusCode(), allocated.body())
            assertEquals(EscrowState.FUNDED, state(escrow.id))
            assertEquals(Money.parse("900.00"), ledger.balance(receipts.unallocated(wallet)), "only the short receipt is left")
            assertEquals(
                "invalid-approval",
                problem(request("ALLOCATE_RECEIPT", mapOf("transactionId" to exact, "escrowId" to waiting().id.toString()))),
                "an allocated receipt never moves again",
            )
        }

        @Test
        fun `a receipt of the escrow's unique device amount is allocated, the platform covering the centimes`() {
            val wallet = "w" + UUID.randomUUID().toString().take(8)
            val escrow = waiting()
            jdbc
                .sql(
                    """
                    INSERT INTO device_deposit_amounts (id, escrow_id, wallet, deposit, amount, buyer_msisdn)
                    VALUES (:id, :escrow, :wallet, 100000, 99963, '0911111111')
                    """.trimIndent(),
                ).param("id", UUID.randomUUID())
                .param("escrow", escrow.id)
                .param("wallet", wallet)
                .update()
            val receipt = unallocated(wallet, Money.ofCentimes(99963))
            val allocated = approved("ALLOCATE_RECEIPT", mapOf("transactionId" to receipt, "escrowId" to escrow.id.toString()))
            assertEquals(200, allocated.statusCode(), allocated.body())
            assertEquals(EscrowState.FUNDED, state(escrow.id))
            assertEquals(Money.ofCentimes(37), ledger.balance(receipts.matchingCost(wallet)))
        }

        @Test
        fun `operators record money the wallet received that no balance delta confirmed`() {
            val txn = txn()
            val cash = ledger.balance(receipts.cash("main"))
            val held = ledger.balance(receipts.unallocated("main"))
            assertEquals(
                "invalid-approval",
                problem(request("RECORD_RECEIPT", mapOf("transactionId" to txn, "amount" to "1000.00"))),
                "evidence is required",
            )
            assertEquals(
                "invalid-approval",
                problem(request("RECORD_RECEIPT", mapOf("transactionId" to txn, "amount" to "0", "evidence" to "x"))),
            )

            val recorded =
                approved(
                    "RECORD_RECEIPT",
                    mapOf("transactionId" to txn, "amount" to "1000.00", "evidence" to "wallet history on the payment phone, 14:02"),
                )
            assertEquals(200, recorded.statusCode(), recorded.body())
            val receipt = tx.execute { receipts.lock(txn) }!!
            assertEquals(ReceiptSource.OPERATOR, receipt.recordedBy)
            assertEquals(ReceiptAllocation.UNALLOCATED, receipt.allocation)
            assertEquals(cash + Money.parse("1000.00"), ledger.balance(receipts.cash("main")))
            assertEquals(held + Money.parse("1000.00"), ledger.balance(receipts.unallocated("main")))
            assertEquals(
                "invalid-approval",
                problem(request("RECORD_RECEIPT", mapOf("transactionId" to txn, "amount" to "1000.00", "evidence" to "again"))),
                "a transaction is recorded once, by whichever path",
            )
            assertEquals(
                "invalid-approval",
                problem(
                    request(
                        "RECORD_RECEIPT",
                        mapOf("transactionId" to unallocated("main", Money.parse("5.00")), "amount" to "5.00", "evidence" to "x"),
                    ),
                ),
                "nor one the device recorded",
            )
        }

        @Test
        fun `operators record a deposit under review that the device never saw, funding the escrow`() {
            val escrow = waiting()
            escrows.flagDepositMismatch(escrow.id, "system:test", "the reference could not be verified")
            val evidence = "Verify.ET lookup: 1000.00 ETB to our wallet"
            assertEquals(
                "invalid-approval",
                problem(
                    request(
                        "RECORD_RECEIPT",
                        mapOf("transactionId" to txn(), "amount" to "900.00", "evidence" to evidence, "escrowId" to escrow.id.toString()),
                    ),
                ),
                "it must be the deposit",
            )
            val txn = txn()
            val funded =
                approved(
                    "RECORD_RECEIPT",
                    mapOf("transactionId" to txn, "amount" to "1000.00", "evidence" to evidence, "escrowId" to escrow.id.toString()),
                )
            assertEquals(200, funded.statusCode(), funded.body())
            assertEquals(EscrowState.FUNDED, state(escrow.id))
            assertEquals(escrow.id, tx.execute { receipts.lock(txn) }!!.escrowId)

            // An escrow that moves on before the approval: nothing is recorded.
            val other = waiting()
            escrows.flagDepositMismatch(other.id, "system:test", "the reference could not be verified")
            val late = txn()
            val requested =
                request(
                    "RECORD_RECEIPT",
                    mapOf("transactionId" to late, "amount" to "1000.00", "evidence" to evidence, "escrowId" to other.id.toString()),
                )
            assertEquals(201, requested.statusCode(), requested.body())
            assertEquals(200, send("/admin/v1/escrows/${other.id}/reject-deposit", mapOf("reason" to "the buyer cancelled")).statusCode())
            val approval = send("/admin/v1/approvals/${body(requested)["id"].asString()}/approve", token = checker)
            assertEquals("approval-not-applicable", problem(approval))
            assertFalse(receipts.exists(late), "nothing is recorded when the escrow moved on")
        }

        @Test
        fun `one operator lowers a limit alone, and raising it needs a second operator`() {
            fun limit(controls: JsonNode) =
                controls["limits"].first { it["name"].asString() == "VERIFY_ONLY_CAP" }["value"]["minor"].asString().toLong()

            fun lower(minor: Long) =
                send(
                    "/admin/v1/controls/limits/VERIFY_ONLY_CAP/lower",
                    mapOf("value" to mapOf("minor" to minor.toString(), "currency" to "ETB"), "reason" to "staging moves real money"),
                )
            val before = limit(body(get("/admin/v1/controls")))

            val lowered = lower(before - 100)
            assertEquals(200, lowered.statusCode(), lowered.body())
            assertEquals(before - 100, limit(body(lowered)))
            assertEquals("invalid-request", problem(lower(before)), "lowering cannot raise it back")
            assertEquals("invalid-request", problem(lower(0)), "nor take it to zero")
            val unknown =
                send(
                    "/admin/v1/controls/limits/NO_SUCH_LIMIT/lower",
                    mapOf(
                        "value" to mapOf("minor" to "1", "currency" to "ETB"),
                        "reason" to "x",
                    ),
                )
            assertEquals(404, unknown.statusCode())
            assertFails("the database refuses a rise without an approval") {
                jdbc.sql("UPDATE ops_limits SET value = value + 1, approval_id = NULL WHERE name = 'VERIFY_ONLY_CAP'").update()
            }

            // Back up again: only with a second operator's approval.
            val raised = approved("SET_LIMIT", mapOf("name" to "VERIFY_ONLY_CAP", "value" to before))
            assertEquals(200, raised.statusCode(), raised.body())
            assertEquals(before, limit(body(get("/admin/v1/controls"))))
        }

        @Test
        fun `operators issue one-time codes to enrol payment phones`() {
            val operator = TestTokens.operator()
            val issued = send("/admin/v1/devices/enrolment-codes", token = operator)
            assertEquals(201, issued.statusCode(), issued.body())
            assertTrue(
                body(issued)["code"].asString().matches(Regex("^[0-9A-HJKMNP-TV-Z]{4}-[0-9A-HJKMNP-TV-Z]{4}-[0-9A-HJKMNP-TV-Z]{4}$")),
                issued.body(),
            )
            assertTrue(Instant.parse(body(issued)["expiresAt"].asString()).isAfter(Instant.now().plus(Duration.ofMinutes(29))))
            repeat(2) { assertEquals(201, send("/admin/v1/devices/enrolment-codes", token = operator).statusCode()) }
            assertEquals(
                "too-many-enrolment-codes",
                problem(send("/admin/v1/devices/enrolment-codes", token = operator)),
                "three unused codes at most",
            )
        }

        @Test
        fun `one operator turns a deposit under review down`() {
            val escrow = waiting()
            assertEquals("illegal-transition", problem(send("/admin/v1/escrows/${escrow.id}/reject-deposit", mapOf("reason" to "x"))))
            escrows.flagDepositMismatch(escrow.id, "system:test", "received 400 ETB")
            assertEquals(400, send("/admin/v1/escrows/${escrow.id}/reject-deposit", mapOf("reason" to "")).statusCode())
            val rejected = send("/admin/v1/escrows/${escrow.id}/reject-deposit", mapOf("reason" to "the buyer asked to cancel"))
            assertEquals(200, rejected.statusCode(), rejected.body())
            assertEquals("CANCELLED", body(rejected)["state"].asString())
            assertEquals(404, send("/admin/v1/escrows/${UUID.randomUUID()}/reject-deposit", mapOf("reason" to "x")).statusCode())
        }

        @Test
        fun `operators look a transaction up on Verify ET and see what the ledger has`() {
            val wallet = "w" + UUID.randomUUID().toString().take(8)
            val recorded = unallocated(wallet, Money.parse("1000.00"))
            val found = send("/admin/v1/verify-et/lookups", mapOf("reference" to recorded))
            assertEquals(200, found.statusCode(), found.body())
            assertEquals("VERIFIED", body(found)["status"].asString())
            assertEquals("100000", body(found)["receipt"]["amount"]["minor"].asString())
            assertEquals(true, body(found)["receipt"]["receiverMatched"].asBoolean())
            assertEquals("UNALLOCATED", body(found)["recorded"]["allocation"].asString())
            assertEquals(wallet, body(found)["recorded"]["wallet"].asString())

            val missing = body(send("/admin/v1/verify-et/lookups", mapOf("reference" to "NV00000001")))
            assertEquals("NOT_VERIFIED", missing["status"].asString())
            assertNull(missing["recorded"])

            val queued = body(send("/admin/v1/verify-et/lookups", mapOf("reference" to "QQ00000001")))
            assertEquals("QUEUED", queued["status"].asString())
            val polled =
                send(
                    "/admin/v1/verify-et/lookups/${queued["lookupId"].asString()}/poll",
                    mapOf("reference" to "QQ00000001", "requestId" to queued["requestId"].asString()),
                )
            assertEquals("VERIFIED", body(polled)["status"].asString(), polled.body())

            assertEquals(400, send("/admin/v1/verify-et/lookups", mapOf("reference" to "not a ref")).statusCode())
            assertEquals(
                403,
                send("/admin/v1/verify-et/lookups", mapOf("reference" to recorded), token = TestTokens.customer()).statusCode(),
            )
        }
    }
