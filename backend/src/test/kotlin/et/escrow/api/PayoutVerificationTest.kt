package et.escrow.api

import et.escrow.TestcontainersConfiguration
import et.escrow.devices.DeviceGateway
import et.escrow.devices.DeviceRequests
import et.escrow.devices.DeviceStatus
import et.escrow.devices.Devices
import et.escrow.devices.DevicesTest
import et.escrow.devices.EnrolmentCodes
import et.escrow.devices.PayoutVerifications
import et.escrow.devices.TestAttestation
import et.escrow.escrow.EscrowService
import et.escrow.escrow.EscrowState
import et.escrow.escrow.EscrowView
import et.escrow.escrow.FeePayer
import et.escrow.escrow.NewAgreement
import et.escrow.escrow.Party
import et.escrow.ops.AlertSeverity
import et.escrow.ops.Alerts
import et.escrow.ops.Approvals
import et.escrow.ops.SystemFlag
import et.escrow.ops.SystemFlags
import et.escrow.payments.IntentStatus
import et.escrow.payments.PaymentIntent
import et.escrow.payments.PaymentIntents
import et.escrow.payments.PayoutWorker
import et.escrow.payments.ReferenceEvidence
import et.escrow.payments.ScriptedVerifier
import et.escrow.payments.ScriptedVerifierConfiguration
import et.escrow.payments.Severity
import et.escrow.payments.VerificationOutcome
import et.escrow.payments.VerificationRequest
import et.escrow.recon.BalanceSource
import et.escrow.recon.WalletReconciliation
import et.escrow.shared.Money
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.KeyPair
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.UUID
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Verify.ET payout evidence end to end (roadmap 3.7, VERIFY_ET_PLAN §5): with a verifier configured, a device payout
 * counts as sent only once Telebirr's receipt confirms its debit SMS.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "audit.anchors.enabled=false",
        "ledger.snapshots.enabled=false",
        "escrow.timers.enabled=false",
        "payments.payouts.enabled=false",
        "payments.resolver.enabled=false",
        "payments.inbox.enabled=false",
        "payments.deposit-claims.enabled=false",
        "payments.device-deposits.enabled=false",
        "payments.payout-verification.enabled=false",
        "recon.enabled=false",
        "payments.telebirr.wallet-id=" + PayoutVerificationTest.WALLET,
        "payments.telebirr.wallet-name=Escrow Wallet",
        "payments.device-gateway.enabled=true",
        "payments.payouts.retry-delay=PT0S",
        "payments.device-gateway.fee-reserve=20.00",
        "devices.commands.poll-wait=PT0S",
        "devices.attestation.status-refresh.enabled=false",
        "devices.attestation.signing-cert-sha256=ABABABABABABABABABABABABABABABABABABABABABABABABABABABABABABABAB",
        "devices.attestation.min-os-patch-level=2026-01",
        "devices.requests.prune.enabled=false",
        "devices.requests.enrolment-per-minute=200",
    ],
)
@Import(TestcontainersConfiguration::class, DevicesTest.TestPki::class, ScriptedVerifierConfiguration::class)
class PayoutVerificationTest
    @Autowired
    constructor(
        @Value("\${local.server.port}") private val port: Int,
        private val codes: EnrolmentCodes,
        private val devices: Devices,
        private val approvals: Approvals,
        private val gateway: DeviceGateway,
        private val verifications: PayoutVerifications,
        private val verifier: ScriptedVerifier,
        private val worker: PayoutWorker,
        private val intents: PaymentIntents,
        private val escrows: EscrowService,
        private val alerts: Alerts,
        private val flags: SystemFlags,
        private val reconciliation: WalletReconciliation,
        private val jdbc: JdbcClient,
        private val tx: TransactionTemplate,
    ) {
        private val http = HttpClient.newHttpClient()
        private val json = JsonMapper()
        private val random = SecureRandom()
        private val b64 = Base64.getUrlEncoder().withoutPadding()
        private val tag = UUID.randomUUID().toString().takeLast(12)
        private val buyer = "user:buyer-$tag"
        private val seller = "user:seller-$tag"
        private val deposit = Money.parse("5000.00")
        private val provider = "telebirr:$WALLET"

        private class Phone(
            val id: String,
            val keys: KeyPair,
            val ticket: String,
        ) {
            val uuid: UUID get() = UUID.fromString(id)
        }

        private fun send(
            method: String,
            path: String,
            body: String = "",
            headers: Map<String, String> = emptyMap(),
        ): HttpResponse<String> {
            val builder = HttpRequest.newBuilder(URI.create("http://localhost:$port$path")).header("Content-Type", "application/json")
            headers.forEach { (k, v) -> builder.header(k, v) }
            builder.method(method, if (body.isEmpty()) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofString(body))
            return http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        }

        private fun call(
            phone: Phone,
            method: String,
            path: String,
            body: String = "",
            ticket: String? = phone.ticket,
        ): HttpResponse<String> {
            val timestamp = System.currentTimeMillis().toString()
            val nonce = b64.encodeToString(ByteArray(16).also(random::nextBytes))
            val canonical = DeviceRequests.canonical(method, path, timestamp, nonce, body.toByteArray())
            val headers =
                mapOf(
                    "X-Device-Id" to phone.id,
                    "X-Device-Timestamp" to timestamp,
                    "X-Device-Nonce" to nonce,
                    "X-Device-Signature" to b64.encodeToString(TestAttestation.sign(phone.keys.private, canonical.toByteArray())),
                ) + listOfNotNull(ticket?.let { "Authorization" to "Ticket $it" })
            return send(method, path, body, headers)
        }

        private fun read(response: HttpResponse<String>): JsonNode = json.readTree(response.body())

        /** An enrolled phone, assigned to the wallet by two operators, that has polled once: ready to pay out. */
        private fun payoutPhone(): Phone {
            val challenge = read(send("POST", "/device/v1/enrolment/challenge"))
            val keys = TestAttestation.ecKeys()
            val nonce = Base64.getUrlDecoder().decode(challenge["nonce"].asString())
            val chain = DevicesTest.PKI.encoded(TestAttestation.Options(nonce, leaf = keys)).map(b64::encodeToString)
            val body =
                json.writeValueAsString(
                    mapOf(
                        "challengeId" to challenge["challengeId"].asString(),
                        "chain" to chain,
                        "label" to "Payout phone",
                        "enrolmentCode" to codes.issue("user:operator-${UUID.randomUUID()}").code,
                    ),
                )
            val response = read(send("POST", "/device/v1/enrolment", body))
            val phone = Phone(response["deviceId"].asString(), keys, response["ticket"].asString())
            val request =
                approvals.request(
                    "ASSIGN_PAYOUT_DEVICE",
                    mapOf("wallet" to WALLET, "deviceId" to phone.id),
                    "payout phone",
                    "user:maker-$tag",
                )
            approvals.approve(request.id, "user:checker-$tag")
            assertEquals(204, call(phone, "GET", NEXT).statusCode())
            reconciliation.record(WALLET, Money.ofBirr(1_000_000), Instant.now(), BalanceSource.OPERATOR, "user:operator-$tag")
            return phone
        }

        /** The phone takes the command and gets as far as the USSD session ending. Returns the command id. */
        private fun startPayout(phone: Phone): String {
            val response = call(phone, "GET", NEXT)
            assertEquals(200, response.statusCode(), response.body())
            val id = json.readTree(Base64.getUrlDecoder().decode(read(response)["command"].asString()))["id"].asString()
            for (state in listOf("VERIFIED", "STARTED", "USSD_DONE")) {
                assertEquals(
                    204,
                    call(phone, "POST", "/device/v1/commands/$id/ack", json.writeValueAsString(mapOf("state" to state))).statusCode(),
                )
            }
            return id
        }

        private fun result(
            phone: Phone,
            commandId: String,
            status: String,
            reason: String,
        ) = call(
            phone,
            "POST",
            "/device/v1/commands/$commandId/result",
            json.writeValueAsString(mapOf("status" to status, "reason" to reason, "evidence" to emptyMap<String, String>())),
        )

        /** The Telebirr debit SMS for a payout of 4,950.00 to [to], as the phone forwards it. */
        private fun sms(
            phone: Phone,
            to: String,
            transactionId: String,
        ): HttpResponse<String> {
            val time = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss").format(Instant.now().atOffset(ZoneOffset.ofHours(3)))
            val body =
                "Dear Tewodros \nYou have transferred ETB 4,950.00 to Abebe Kebede (2519****${to.takeLast(4)}) on $time. " +
                    "Your transaction number is $transactionId. " +
                    "The service fee is  ETB 3.48 and  15% VAT on the service fee is ETB 0.52. " +
                    "Your current E-Money Account  balance is ETB 999,999.99.\n\nThank you for using telebirr\nEthio telecom"
            val event =
                json.writeValueAsString(
                    mapOf("dedupeKey" to transactionId, "sender" to "127", "receivedAt" to Instant.now().toString(), "body" to body),
                )
            return call(phone, "POST", "/device/v1/events/sms", event, ticket = null)
        }

        private fun txn() =
            "D" +
                UUID
                    .randomUUID()
                    .toString()
                    .filter(Char::isLetterOrDigit)
                    .uppercase()
                    .take(9)

        private fun number() = "09${Random.nextInt(10_000_000, 99_999_999)}"

        private fun releasePending(to: String): EscrowView {
            val escrow =
                escrows.create(
                    NewAgreement(
                        buyerId = buyer,
                        sellerId = seller,
                        amount = deposit,
                        feeBasisPoints = 100,
                        feePayer = FeePayer.SELLER,
                        description = "Used phone",
                        deliveryDeadline = Instant.now().plus(3, ChronoUnit.DAYS),
                        inspectionHours = 48,
                        termsVersion = "2026-10-v1",
                        payoutDestination = "telebirr:$to",
                        refundDestination = "telebirr:${number()}",
                    ),
                    buyer,
                )
            escrows.accept(escrow.id, Party.BUYER, buyer)
            escrows.accept(escrow.id, Party.SELLER, seller)
            escrows.confirmDeposit(escrow.id, provider, "IN-${escrow.id}", deposit, "system:deposits")
            return escrows.confirmReceipt(escrow.id, buyer)
        }

        /** Runs the payout worker for [escrow] alone (other test classes share the database). */
        private fun submit(escrow: EscrowView): PaymentIntent {
            val others =
                jdbc
                    .sql("SELECT id FROM escrows WHERE state IN ('RELEASE_PENDING', 'REFUND_PENDING') AND id <> :id")
                    .param("id", escrow.id)
                    .query(UUID::class.java)
                    .list()
                    .filterNotNull()
                    .toMutableSet()
            val intent = assertNotNull(worker.prepareNext(skipped = others))
            assertEquals(IntentStatus.SUBMITTED, worker.execute(intent))
            return intents.find(intent.id)
        }

        private fun state(escrow: EscrowView) = escrows.find(escrow.id).state

        private fun status(intent: PaymentIntent) = intents.find(intent.id).status

        /** Telebirr's receipt for a payout of 4,950.00 to [to], from our wallet, with [change] applied. */
        private fun receipt(
            to: String,
            change: (ReferenceEvidence) -> ReferenceEvidence = { it },
        ): (VerificationRequest) -> VerificationOutcome =
            { request ->
                VerificationOutcome.Verified(
                    change(
                        ReferenceEvidence(
                            "telebirr",
                            request.reference,
                            Money.parse("4950.00"),
                            "2519****${to.takeLast(4)}",
                            "Abebe Kebede",
                            "Escrow Wallet",
                            Instant.now(),
                            true,
                            null,
                            """{"amount":4950.00}""",
                        ),
                    ),
                )
            }

        private fun later(minutes: Long) = Instant.now().plus(minutes, ChronoUnit.MINUTES)

        /** Moves a command's lifetime [by] into the past, as if that much time had gone by. Bypasses the guard trigger. */
        private fun age(
            commandId: String,
            by: Duration,
        ) {
            tx.execute {
                jdbc.sql("SET LOCAL session_replication_role = replica").update()
                jdbc
                    .sql(
                        """
                        UPDATE device_commands
                        SET issued_at = issued_at - CAST(:by AS interval), expires_at = expires_at - CAST(:by AS interval),
                            delivered_at = delivered_at - CAST(:by AS interval), verified_at = verified_at - CAST(:by AS interval),
                            started_at = started_at - CAST(:by AS interval), ussd_done_at = ussd_done_at - CAST(:by AS interval),
                            reported_at = reported_at - CAST(:by AS interval)
                        WHERE id = :id
                        """.trimIndent(),
                    ).param("by", "${by.toSeconds()} seconds")
                    .param("id", UUID.fromString(commandId))
                    .update()
            }
        }

        private fun resumePayouts() {
            if (!flags.isOn(SystemFlag.PAYOUTS_PAUSED)) return
            val request = approvals.request("SET_FLAG", mapOf("key" to "payouts_paused", "enabled" to false), "test", "user:maker-$tag")
            approvals.approve(request.id, "user:checker-$tag")
        }

        @Test
        @Tag("security")
        fun `a debit SMS pays out only once Telebirr's receipt confirms it`() {
            assertTrue(gateway.verifyPayouts, "a configured verifier makes the check mandatory")
            val phone = payoutPhone()
            val to = number()
            val escrow = releasePending(to)
            val intent = submit(escrow)
            val id = startPayout(phone)
            val transactionId = txn()
            verifier.script(transactionId, receipt(to))

            assertEquals(202, sms(phone, to, transactionId).statusCode())
            assertEquals(IntentStatus.SUBMITTED, status(intent), "the SMS alone pays nothing")
            assertEquals(PayoutVerifications.PENDING, verifications.status(UUID.fromString(id)))
            assertEquals(204, result(phone, id, "SUCCEEDED", "debit SMS received").statusCode())
            assertEquals(IntentStatus.SUBMITTED, status(intent), "nor does the phone's word")

            verifications.processDue()
            assertEquals(PayoutVerifications.VERIFIED, verifications.status(UUID.fromString(id)))
            assertEquals(IntentStatus.SUCCEEDED, status(intent))
            assertEquals(EscrowState.RELEASED, state(escrow))
            assertEquals(1, verifier.calls[transactionId], "verified once")
            assertEquals(
                transactionId,
                jdbc
                    .sql("SELECT transaction_id FROM device_commands WHERE id = :id")
                    .param("id", UUID.fromString(id))
                    .query(String::class.java)
                    .single(),
            )
        }

        @Test
        @Tag("security")
        fun `a receipt that contradicts the SMS pauses payouts, quarantines the phone and never pays`() {
            val phone = payoutPhone()
            val to = number()
            val escrow = releasePending(to)
            val intent = submit(escrow)
            val id = startPayout(phone)
            val transactionId = txn()
            verifier.script(transactionId, receipt(to) { it.copy(amount = Money.parse("49.50")) })
            try {
                sms(phone, to, transactionId)
                verifications.processDue()

                assertEquals(PayoutVerifications.MISMATCH, verifications.status(UUID.fromString(id)))
                assertTrue(flags.isOn(SystemFlag.PAYOUTS_PAUSED))
                assertEquals(DeviceStatus.QUARANTINED, devices.find(phone.uuid)?.status)
                assertTrue(alerts.open().any { it.kind == DeviceGateway.KIND_CONTRADICTION && it.subject == intent.id.toString() })
                assertNotEquals(IntentStatus.SUCCEEDED, status(intent))
                age(id, Duration.ofMinutes(40))
                assertEquals(IntentStatus.UNKNOWN, gateway.settle(UUID.fromString(id)), "left for operators, never FAILED")
                assertEquals(EscrowState.PAYOUT_UNKNOWN, state(escrow))
            } finally {
                resumePayouts()
            }
        }

        @Test
        @Tag("security")
        fun `a receipt to another number or from another wallet contradicts the SMS too`() {
            for (change in listOf<(ReferenceEvidence) -> ReferenceEvidence>(
                { it.copy(receiverAccount = "2519****0000") },
                { it.copy(senderName = "Someone Else") },
                { it.copy(transactionTime = Instant.now().minus(Duration.ofHours(2))) },
            )) {
                val phone = payoutPhone()
                val to = number().dropLast(4) + "1234"
                val escrow = releasePending(to)
                val intent = submit(escrow)
                val id = startPayout(phone)
                val transactionId = txn()
                verifier.script(transactionId, receipt(to, change))
                try {
                    sms(phone, to, transactionId)
                    verifications.processDue()
                    assertEquals(PayoutVerifications.MISMATCH, verifications.status(UUID.fromString(id)))
                    assertNotEquals(IntentStatus.SUCCEEDED, status(intent))
                } finally {
                    resumePayouts()
                }
            }
        }

        @Test
        @Tag("security")
        fun `a missing receipt is re-checked, then left UNKNOWN for operators, never FAILED`() {
            val phone = payoutPhone()
            val to = number()
            val escrow = releasePending(to)
            val intent = submit(escrow)
            val id = startPayout(phone)
            val transactionId = txn()
            verifier.script(transactionId, { VerificationOutcome.NotVerified("not_found") })
            sms(phone, to, transactionId)

            verifications.processDue()
            assertEquals(PayoutVerifications.PENDING, verifications.status(UUID.fromString(id)), "receipts can lag the SMS")
            verifications.processDue(asOf = later(1))
            assertEquals(1, verifier.calls[transactionId], "not re-checked before the delay")
            verifications.processDue(asOf = later(3))
            assertEquals(2, verifier.calls[transactionId])
            verifications.processDue(asOf = later(32))
            assertEquals(PayoutVerifications.NOT_FOUND, verifications.status(UUID.fromString(id)))
            assertTrue(
                alerts.open().any {
                    it.kind == PayoutVerifications.KIND_UNVERIFIED && it.subject == id && it.severity == AlertSeverity.CRITICAL
                },
            )
            age(id, Duration.ofMinutes(40))
            assertEquals(IntentStatus.UNKNOWN, gateway.settle(UUID.fromString(id)))
            assertEquals(EscrowState.PAYOUT_UNKNOWN, state(escrow))
            assertEquals(
                1,
                jdbc
                    .sql("SELECT count(*) FROM device_commands WHERE intent_id = :i")
                    .param("i", intent.id)
                    .query(Long::class.java)
                    .single(),
            )
        }

        @Test
        fun `while Verify_ET is down the payout waits, and operators hear about it`() {
            val phone = payoutPhone()
            val to = number()
            val escrow = releasePending(to)
            val intent = submit(escrow)
            val id = startPayout(phone)
            val transactionId = txn()
            verifier.script(
                transactionId,
                { VerificationOutcome.Unavailable("Verify.ET is switched off", Severity.TRANSIENT) },
                { VerificationOutcome.Unavailable("Verify.ET is switched off", Severity.TRANSIENT) },
                receipt(to),
            )
            sms(phone, to, transactionId)
            verifications.processDue()
            assertEquals(PayoutVerifications.PENDING, verifications.status(UUID.fromString(id)))
            verifications.processDue(asOf = later(31))
            assertTrue(alerts.open().any { it.kind == PayoutVerifications.KIND_UNVERIFIED && it.subject == id })
            assertEquals(IntentStatus.SUBMITTED, status(intent))

            verifications.processDue(asOf = later(40))
            assertEquals(PayoutVerifications.VERIFIED, verifications.status(UUID.fromString(id)))
            assertEquals(IntentStatus.SUCCEEDED, status(intent))
        }

        @Test
        @Tag("security")
        fun `a late debit SMS for an UNKNOWN payout is verified, then settles it`() {
            val phone = payoutPhone()
            val to = number()
            val escrow = releasePending(to)
            val intent = submit(escrow)
            val id = startPayout(phone)
            assertEquals(204, result(phone, id, "UNKNOWN", "no debit SMS from 127 within PT3M").statusCode())
            assertEquals(IntentStatus.UNKNOWN, status(intent))

            val transactionId = txn()
            verifier.script(transactionId, receipt(to))
            sms(phone, to, transactionId)
            assertEquals(IntentStatus.UNKNOWN, status(intent), "not before Telebirr's receipt confirms it")
            verifications.processDue()
            assertEquals(IntentStatus.SUCCEEDED, status(intent))
            assertEquals(EscrowState.RELEASED, state(escrow))
        }

        @Test
        fun `the database keeps a check final and what it checks unchangeable`() {
            val phone = payoutPhone()
            val to = number()
            val escrow = releasePending(to)
            submit(escrow)
            val id = UUID.fromString(startPayout(phone))
            val transactionId = txn()
            verifier.script(transactionId, receipt(to))
            sms(phone, to, transactionId)
            assertFails("what is checked never changes") {
                jdbc.sql("UPDATE payout_verifications SET fee = 0, version = version + 1 WHERE command_id = :id").param("id", id).update()
            }
            assertFails("checks are never deleted") {
                jdbc.sql("DELETE FROM payout_verifications WHERE command_id = :id").param("id", id).update()
            }
            assertFails("a check starts PENDING") {
                jdbc
                    .sql(
                        "INSERT INTO payout_verifications (command_id, transaction_id, fee, status) VALUES (:id, 'DZZZZZZZZ1', 0, 'VERIFIED')",
                    ).param("id", id)
                    .update()
            }
            verifications.processDue()
            assertFails("a decided check is final") {
                jdbc
                    .sql("UPDATE payout_verifications SET status = 'PENDING', version = version + 1 WHERE command_id = :id")
                    .param("id", id)
                    .update()
            }
        }

        companion object {
            const val WALLET = "verify-test"
            private const val NEXT = "/device/v1/commands/next"
            private val COMMAND_KEYS: KeyPair = TestAttestation.ecKeys()

            @JvmStatic
            @DynamicPropertySource
            fun commandKey(registry: DynamicPropertyRegistry) {
                registry.add("devices.command-key.private-key") { Base64.getEncoder().encodeToString(COMMAND_KEYS.private.encoded) }
            }
        }
    }
