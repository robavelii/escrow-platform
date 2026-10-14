package et.escrow.api

import et.escrow.TestcontainersConfiguration
import et.escrow.devices.DeviceGateway
import et.escrow.devices.DeviceRequests
import et.escrow.devices.DeviceStatus
import et.escrow.devices.Devices
import et.escrow.devices.DevicesTest
import et.escrow.devices.EnrolmentCodes
import et.escrow.devices.TestAttestation
import et.escrow.escrow.EscrowService
import et.escrow.escrow.EscrowState
import et.escrow.escrow.EscrowView
import et.escrow.escrow.FeePayer
import et.escrow.escrow.NewAgreement
import et.escrow.escrow.Party
import et.escrow.ledger.AccountCode
import et.escrow.ledger.LedgerService
import et.escrow.ledger.UnknownAccountException
import et.escrow.ops.Alerts
import et.escrow.ops.Approvals
import et.escrow.ops.SystemFlag
import et.escrow.ops.SystemFlags
import et.escrow.payments.IntentStatus
import et.escrow.payments.NewPayout
import et.escrow.payments.Observation
import et.escrow.payments.PaymentIntent
import et.escrow.payments.PaymentIntents
import et.escrow.payments.PaymentProviders
import et.escrow.payments.PayoutDestination
import et.escrow.payments.PayoutKind
import et.escrow.payments.PayoutSettlement
import et.escrow.payments.PayoutWorker
import et.escrow.recon.BalanceSource
import et.escrow.recon.ReconStatus
import et.escrow.recon.WalletReconciliation
import et.escrow.shared.Money
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.core.io.ClassPathResource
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
import java.security.Signature
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.UUID
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The device gateway end to end: a phone over HTTP, the payout worker, and the ledger (roadmap 3.5). */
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
        "recon.enabled=false",
        "payments.telebirr.wallet-id=" + DeviceGatewayTest.WALLET,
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
@Import(TestcontainersConfiguration::class, DevicesTest.TestPki::class)
class DeviceGatewayTest
    @Autowired
    constructor(
        @Value("\${local.server.port}") private val port: Int,
        private val codes: EnrolmentCodes,
        private val devices: Devices,
        private val approvals: Approvals,
        private val gateway: DeviceGateway,
        private val providers: PaymentProviders,
        private val worker: PayoutWorker,
        private val intents: PaymentIntents,
        private val escrows: EscrowService,
        private val ledger: LedgerService,
        private val alerts: Alerts,
        private val flags: SystemFlags,
        private val settlement: PayoutSettlement,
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
        private val net = Money.parse("4950.00")
        private val reserve = Money.parse("20.00")
        private val provider = "telebirr:$WALLET"

        private class Phone(
            val id: String,
            val keys: KeyPair,
            val ticket: String,
        ) {
            val uuid: UUID get() = UUID.fromString(id)
        }

        // The phone ------------------------------------------------------------------------------------------------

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

        /** A request as the app's RequestSigner signs it, with the phone's ticket unless [ticket] says otherwise. */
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

        private fun problemType(response: HttpResponse<String>) = read(response)["type"].asString()

        private fun enrol(): Phone {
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
            return Phone(response["deviceId"].asString(), keys, response["ticket"].asString())
        }

        /**
         * An enrolled phone, assigned to the wallet by two operators, that has polled once and read the wallet's
         * balance: ready to pay out. (Without a balance reading, the reconciliation after the first payout would find
         * the wallet unobserved and pause payouts.)
         */
        private fun payoutPhone(): Phone {
            val phone = enrol()
            assign(phone)
            assertEquals(204, call(phone, "GET", NEXT).statusCode())
            observe(cash())
            return phone
        }

        private fun observe(balance: Money) =
            reconciliation.record(WALLET, balance, Instant.now(), BalanceSource.OPERATOR, "user:operator-$tag")

        private fun assign(phone: Phone) {
            val request =
                approvals.request(
                    "ASSIGN_PAYOUT_DEVICE",
                    mapOf("wallet" to WALLET, "deviceId" to phone.id),
                    "payout phone",
                    "user:maker-$tag",
                )
            approvals.approve(request.id, "user:checker-$tag")
        }

        private fun poll(phone: Phone): JsonNode {
            val response = call(phone, "GET", NEXT)
            assertEquals(200, response.statusCode(), response.body())
            return read(response)
        }

        private fun ack(
            phone: Phone,
            commandId: String,
            state: String,
        ) = call(phone, "POST", "/device/v1/commands/$commandId/ack", json.writeValueAsString(mapOf("state" to state)))

        private fun result(
            phone: Phone,
            commandId: String,
            status: String,
            reason: String? = null,
            evidence: Map<String, String> = emptyMap(),
            ticket: String? = phone.ticket,
        ) = call(
            phone,
            "POST",
            "/device/v1/commands/$commandId/result",
            json.writeValueAsString(mapOf("status" to status, "reason" to reason, "evidence" to evidence)),
            ticket,
        )

        /** The phone takes the command and gets as far as the USSD session ending. Returns the command id. */
        private fun startPayout(phone: Phone): String {
            val id = commandOf(poll(phone))["id"].asString()
            assertEquals(204, ack(phone, id, "VERIFIED").statusCode())
            assertEquals(204, ack(phone, id, "STARTED").statusCode())
            assertEquals(204, ack(phone, id, "USSD_DONE").statusCode())
            return id
        }

        private fun commandOf(envelope: JsonNode): JsonNode = json.readTree(Base64.getUrlDecoder().decode(envelope["command"].asString()))

        /** A Telebirr debit SMS, as the phone would forward it. */
        private fun sms(
            phone: Phone,
            amount: String,
            to: String,
            at: Instant = Instant.now(),
            transactionId: String = txn(),
        ): HttpResponse<String> {
            val time = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss").format(at.atOffset(ZoneOffset.ofHours(3)))
            val masked = "2519****" + to.takeLast(4)
            val body =
                "Dear Tewodros \nYou have transferred ETB $amount to Abebe Kebede ($masked) on $time. " +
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

        // The escrow -----------------------------------------------------------------------------------------------

        private fun number() = "09${Random.nextInt(10_000_000, 99_999_999)}"

        private fun releasePending(to: String = number()): EscrowView {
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

        /** The payout worker's first step for [escrow] alone (other test classes share the database). */
        private fun prepare(escrow: EscrowView): PaymentIntent? {
            val others =
                jdbc
                    .sql("SELECT id FROM escrows WHERE state IN ('RELEASE_PENDING', 'REFUND_PENDING') AND id <> :id")
                    .param("id", escrow.id)
                    .query(UUID::class.java)
                    .list()
                    .filterNotNull()
                    .toMutableSet()
            return worker.prepareNext(skipped = others)
        }

        /** Runs the payout worker for [escrow] alone (other test classes share the database). */
        private fun submit(escrow: EscrowView): PaymentIntent? {
            val others =
                jdbc
                    .sql("SELECT id FROM escrows WHERE state IN ('RELEASE_PENDING', 'REFUND_PENDING') AND id <> :id")
                    .param("id", escrow.id)
                    .query(UUID::class.java)
                    .list()
                    .filterNotNull()
                    .toMutableSet()
            val intent = worker.prepareNext(skipped = others) ?: return null
            assertEquals(IntentStatus.SUBMITTED, worker.execute(intent))
            return intents.find(intent.id)
        }

        private fun state(escrow: EscrowView) = escrows.find(escrow.id).state

        private fun status(intent: PaymentIntent) = intents.find(intent.id).status

        private fun commandFor(intent: PaymentIntent): UUID =
            jdbc
                .sql("SELECT id FROM device_commands WHERE intent_id = :intent")
                .param("intent", intent.id)
                .query(UUID::class.java)
                .single()

        private fun balance(code: String) =
            try {
                ledger.balance(AccountCode(code))
            } catch (e: UnknownAccountException) {
                Money.ZERO
            }

        private fun cash() = balance("asset:provider:$provider")

        private fun inFlight() = balance("clearing:payouts_in_flight:$provider")

        private fun fees() = balance("expense:provider_fees:$provider")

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

        private fun assertRejected(
            message: String,
            block: () -> Unit,
        ) {
            val error = assertFails { tx.execute { block() } }
            val text = generateSequence(error) { it.cause }.joinToString(" | ") { it.message.orEmpty() }
            assertTrue(message in text, "expected '$message' in: $text")
        }

        // Tests ----------------------------------------------------------------------------------------------------

        @Test
        @Tag("security")
        fun `a payout is one signed command for the assigned phone, paid only on a debit SMS that fits it`() {
            val phone = payoutPhone()
            val to = number()
            val escrow = releasePending(to)
            val (cashBefore, inFlightBefore, feesBefore) = Triple(cash(), inFlight(), fees())
            val intent = assertNotNull(submit(escrow))
            assertEquals(provider, intent.provider)
            assertEquals(EscrowState.PAYOUT_IN_FLIGHT, state(escrow))
            assertEquals(inFlightBefore + net + reserve, inFlight(), "the fee reserve is in flight beside the amount")

            val envelope = poll(phone)
            val bytes = Base64.getUrlDecoder().decode(envelope["command"].asString())
            val verifier = Signature.getInstance("SHA256withECDSA").apply { initVerify(COMMAND_KEYS.public) }
            verifier.update(bytes)
            assertTrue(verifier.verify(Base64.getUrlDecoder().decode(envelope["signature"].asString())), "signed by the command key")
            val command = json.readTree(bytes)
            assertEquals(commandFor(intent).toString(), command["id"].asString())
            assertEquals(intent.providerReference, command["id"].asString(), "the command id is the provider's reference")
            assertEquals(phone.id, command["deviceId"].asString())
            assertEquals("PAYOUT", command["type"].asString())
            val lifetime = Duration.between(Instant.parse(command["issuedAt"].asString()), Instant.parse(command["expiresAt"].asString()))
            assertTrue(lifetime <= Duration.ofMinutes(10))
            val payload = command["payload"]
            assertEquals(intent.id.toString(), payload["intentId"].asString())
            assertEquals(to, payload["recipient"].asString())
            assertEquals("4950.00", payload["amount"].asString())
            assertEquals("ETB", payload["currency"].asString())
            assertEquals(MENU_SCRIPT_VERSION, payload["menuScript"].asString())
            assertEquals(204, call(phone, "GET", NEXT).statusCode(), "a command is delivered once")

            val id = command["id"].asString()
            assertEquals(204, ack(phone, id, "VERIFIED").statusCode())
            assertEquals(204, ack(phone, id, "STARTED").statusCode())
            assertEquals(204, ack(phone, id, "STARTED").statusCode(), "a repeated ack is harmless")
            assertEquals(204, ack(phone, id, "USSD_DONE").statusCode())
            val fee = Money.parse("4.00")
            assertEquals(
                ReconStatus.MATCHED,
                observe(cashBefore - net - fee).status,
                "the wallet has paid the amount and the fee and the ledger has not settled yet: the reserve covers the fee",
            )
            assertEquals(
                204,
                result(phone, id, "SUCCEEDED", evidence = mapOf("transactionId" to "DFAKE00001", "pin" to "1234")).statusCode(),
            )
            assertEquals(IntentStatus.SUBMITTED, status(intent), "the phone's word alone pays nothing")
            val stored =
                jdbc
                    .sql("SELECT result_evidence::text FROM device_commands WHERE id = :id")
                    .param("id", UUID.fromString(id))
                    .query(String::class.java)
                    .single()
            assertTrue("pin" !in stored, "evidence outside the contract is dropped")

            // Debit SMS that do not fit this payout settle nothing.
            sms(phone, "4,950.01", to)
            sms(phone, "4,950.00", number())
            sms(phone, "4,950.00", to, at = Instant.now().minus(Duration.ofHours(2)))
            assertEquals(IntentStatus.SUBMITTED, status(intent))

            val transactionId = txn()
            assertEquals(202, sms(phone, "4,950.00", to, transactionId = transactionId).statusCode())
            val paid = intents.find(intent.id)
            assertEquals(IntentStatus.SUCCEEDED, paid.status)
            assertEquals(id, paid.providerReference)
            assertEquals(EscrowState.RELEASED, state(escrow))
            assertEquals(
                transactionId,
                jdbc
                    .sql("SELECT transaction_id FROM device_commands WHERE id = :id")
                    .param("id", UUID.fromString(id))
                    .query(String::class.java)
                    .single(),
            )

            assertEquals(inFlightBefore, inFlight(), "nothing left in flight")
            assertEquals(cashBefore - net - fee, cash(), "the wallet paid the amount and Telebirr's fee")
            assertEquals(feesBefore + fee, fees(), "the fee in the SMS is the expense, not the reserve")

            // The same SMS cannot pay for another payout.
            val again = releasePending(to)
            val second = assertNotNull(submit(again))
            startPayout(phone)
            assertEquals(202, sms(phone, "4,950.00", to, transactionId = transactionId).statusCode())
            assertEquals(IntentStatus.SUBMITTED, status(second))
        }

        @Test
        @Tag("security")
        fun `a command the phone never started fails safely and can never start afterwards`() {
            // Never collected: given up once it is too late to deliver.
            val phone = payoutPhone()
            val escrow = releasePending()
            val (inFlightBefore, feesBefore) = inFlight() to fees()
            val intent = assertNotNull(submit(escrow))
            val queued = commandFor(intent).toString()
            age(queued, Duration.ofMinutes(4).plusSeconds(30))
            assertEquals(204, call(phone, "GET", NEXT).statusCode(), "too close to expiry to deliver")
            assertEquals(IntentStatus.FAILED, gateway.settle(UUID.fromString(queued)))
            assertEquals(EscrowState.RELEASE_PENDING, state(escrow), "owed again, for a new attempt")
            assertEquals(inFlightBefore, inFlight(), "the fee reserve is released")
            assertEquals(feesBefore, fees())

            // Collected and verified, but not started before it expired.
            val retry = assertNotNull(submit(escrow))
            val id = commandOf(poll(phone))["id"].asString()
            assertEquals(204, ack(phone, id, "VERIFIED").statusCode())
            age(id, Duration.ofMinutes(5))
            val late = ack(phone, id, "STARTED")
            assertEquals(409, late.statusCode())
            assertEquals("urn:escrow:problem:command-state", problemType(late))
            assertEquals(IntentStatus.FAILED, gateway.settle(UUID.fromString(id)))
            assertEquals(409, ack(phone, id, "STARTED").statusCode(), "given up for good")
            assertEquals(IntentStatus.FAILED, status(retry))

            // Reported before starting (the app was interrupted): nothing was dialled.
            val third = assertNotNull(submit(escrow))
            val rejected = commandOf(poll(phone))["id"].asString()
            assertEquals(204, ack(phone, rejected, "VERIFIED").statusCode())
            assertEquals(204, result(phone, rejected, "UNKNOWN", "interrupted").statusCode())
            assertEquals(IntentStatus.FAILED, status(third))
            assertEquals(409, ack(phone, rejected, "STARTED").statusCode(), "no start after a result")
        }

        @Test
        @Tag("security")
        fun `a started payout is UNKNOWN without evidence, and a late debit SMS still settles it`() {
            val phone = payoutPhone()
            val to = number()
            val escrow = releasePending(to)
            val intent = assertNotNull(submit(escrow))
            val id = startPayout(phone)
            assertEquals(204, result(phone, id, "UNKNOWN", "no debit SMS from 127 within PT3M").statusCode())
            assertEquals(IntentStatus.UNKNOWN, status(intent))
            assertEquals(EscrowState.PAYOUT_UNKNOWN, state(escrow))

            val inFlightBefore = inFlight()
            assertEquals(202, sms(phone, "4,950.00", to).statusCode())
            assertEquals(IntentStatus.SUCCEEDED, status(intent))
            assertEquals(EscrowState.RELEASED, state(escrow))
            assertEquals(inFlightBefore - net - reserve, inFlight())
        }

        @Test
        @Tag("security")
        fun `a started payout reported FAILED counts only after a quiet time, from an active phone, and its retry settles`() {
            val phone = payoutPhone()
            val to = number()
            val escrow = releasePending(to)
            val intent = assertNotNull(submit(escrow))
            val id = startPayout(phone)
            assertEquals(204, result(phone, id, "FAILED", "the menu refused the transfer").statusCode())
            assertEquals(IntentStatus.SUBMITTED, status(intent), "a debit SMS may still be on its way")
            age(id, Duration.ofMinutes(7))
            assertEquals(IntentStatus.FAILED, gateway.settle(UUID.fromString(id)))
            assertEquals(EscrowState.RELEASE_PENDING, state(escrow))

            // The retry pays the same amount to the same number. Its SMS was written after the first attempt had
            // reported, so it cannot be the first attempt's, and it settles the retry.
            val retry = assertNotNull(submit(escrow))
            startPayout(phone)
            assertEquals(202, sms(phone, "4,950.00", to).statusCode())
            assertEquals(IntentStatus.SUCCEEDED, status(retry))
            assertEquals(EscrowState.RELEASED, state(escrow))

            val other = payoutPhone()
            val second = releasePending()
            val intent2 = assertNotNull(submit(second))
            val id2 = startPayout(other)
            devices.quarantine(other.uuid, "integrity check failed", "test")
            assertEquals(204, result(other, id2, "FAILED", "the menu refused the transfer", ticket = null).statusCode())
            assertEquals(IntentStatus.UNKNOWN, status(intent2), "a quarantined phone's word does not release money again")
        }

        @Test
        @Tag("security")
        fun `a debit SMS during the quiet time settles a payout the phone called FAILED`() {
            val phone = payoutPhone()
            val to = number()
            val escrow = releasePending(to)
            val intent = assertNotNull(submit(escrow))
            val id = startPayout(phone)
            assertEquals(204, result(phone, id, "FAILED", "confirmation screen did not match").statusCode())
            assertEquals(202, sms(phone, "4,950.00", to).statusCode())
            assertEquals(IntentStatus.SUCCEEDED, status(intent), "paid, whatever the phone said: never paid twice")
        }

        @Test
        @Tag("security")
        fun `a debit SMS for a payout already failed pauses payouts and quarantines the phone`() {
            val phone = payoutPhone()
            val to = number()
            val escrow = releasePending(to)
            val intent = assertNotNull(submit(escrow))
            val id = startPayout(phone)
            assertEquals(204, result(phone, id, "FAILED", "the menu refused the transfer").statusCode())
            age(id, Duration.ofMinutes(7))
            assertEquals(IntentStatus.FAILED, gateway.settle(UUID.fromString(id)))
            val started =
                jdbc
                    .sql("SELECT started_at FROM device_commands WHERE id = :id")
                    .param("id", UUID.fromString(id))
                    .query(java.sql.Timestamp::class.java)
                    .single()
                    .toInstant()
            try {
                assertEquals(202, sms(phone, "4,950.00", to, at = started.plusSeconds(60)).statusCode())
                assertTrue(flags.isOn(SystemFlag.PAYOUTS_PAUSED), "payouts stop before the escrow is paid again")
                assertEquals(DeviceStatus.QUARANTINED, devices.find(phone.uuid)!!.status)
                assertTrue(alerts.open().any { it.kind == DeviceGateway.KIND_CONTRADICTION && it.subject == intent.id.toString() })
            } finally {
                val resume =
                    approvals.request("SET_FLAG", mapOf("key" to "payouts_paused", "enabled" to false), "test over", "user:maker-$tag")
                approvals.approve(resume.id, "user:checker-$tag")
            }
        }

        @Test
        @Tag("security")
        fun `operators can free a phone whose started payout will never be reported`() {
            val phone = payoutPhone()
            val escrow = releasePending()
            val intent = assertNotNull(submit(escrow))
            val id = startPayout(phone)
            assertNull(submit(releasePending()), "the phone is busy")
            val request = approvals.request("ABANDON_DEVICE_COMMAND", mapOf("commandId" to id), "phone lost", "user:maker-$tag")
            approvals.approve(request.id, "user:checker-$tag")
            assertEquals(IntentStatus.UNKNOWN, status(intent), "it may have been sent: operators resolve it")
            assertTrue(gateway.available(), "the phone is free again")
        }

        @Test
        @Tag("security")
        fun `commands need a ticket and belong to their phone, and a result is final`() {
            val phone = payoutPhone()
            val escrow = releasePending()
            assertNotNull(submit(escrow))
            val noTicket = call(phone, "GET", NEXT, ticket = null)
            assertEquals(401, noTicket.statusCode())
            assertEquals("urn:escrow:problem:ticket-required", problemType(noTicket))
            assertEquals(401, call(phone, "GET", NEXT, ticket = "forged").statusCode())
            val stranger = enrol()
            assertEquals(204, call(stranger, "GET", NEXT).statusCode(), "an unassigned phone gets nothing")

            val id = commandOf(poll(phone))["id"].asString()
            assertEquals(404, ack(stranger, id, "VERIFIED").statusCode(), "another phone's command")
            assertEquals(404, result(stranger, id, "FAILED").statusCode())
            assertEquals(401, call(phone, "POST", "/device/v1/commands/$id/ack", """{"state":"VERIFIED"}""", ticket = null).statusCode())
            assertEquals(409, ack(phone, id, "STARTED").statusCode(), "STARTED needs VERIFIED first")
            assertEquals(204, ack(phone, id, "VERIFIED").statusCode())
            assertEquals(204, ack(phone, id, "STARTED").statusCode())

            assertEquals(204, result(phone, id, "UNKNOWN", "rebooted", ticket = null).statusCode(), "a result needs no ticket")
            assertEquals(204, result(phone, id, "UNKNOWN", "rebooted").statusCode(), "the same result again is fine")
            assertEquals(409, result(phone, id, "FAILED", "changed my mind").statusCode())
            assertTrue(alerts.open().any { it.kind == DeviceGateway.KIND_RESULT_CONFLICT && it.subject == id })
        }

        @Test
        fun `payouts wait, without using up attempts, while the phone is offline or busy`() {
            val phone = enrol()
            assign(phone)
            val escrow = releasePending()
            assertNull(submit(escrow), "the phone has never polled")
            assertEquals(204, call(phone, "GET", NEXT).statusCode())
            val intent = assertNotNull(submit(escrow))
            assertTrue(intents.forEscrow(escrow.id).single().id == intent.id, "no attempt was used up while waiting")

            val busy = releasePending()
            assertNull(submit(busy), "one payout at a time per phone")
            assertTrue(providers.get(provider).available().not())
        }

        @Test
        fun `the menu script is served as packaged, signed by the command key`() {
            val phone = enrol()
            assertEquals(401, call(phone, "GET", "/device/v1/menu-script", ticket = null).statusCode())
            val response = call(phone, "GET", "/device/v1/menu-script")
            assertEquals(200, response.statusCode())
            val envelope = read(response)
            val bytes = Base64.getUrlDecoder().decode(envelope["script"].asString())
            assertContentEquals(ClassPathResource("menu-scripts/telebirr.json").contentAsByteArray, bytes)
            val verifier = Signature.getInstance("SHA256withECDSA").apply { initVerify(COMMAND_KEYS.public) }
            verifier.update(bytes)
            assertTrue(verifier.verify(Base64.getUrlDecoder().decode(envelope["signature"].asString())))
            assertEquals(MENU_SCRIPT_VERSION, json.readTree(bytes)["version"].asInt().toString())
        }

        @Test
        @Tag("security")
        fun `the database refuses commands and steps the protocol forbids`() {
            val phone = payoutPhone()
            val escrow = releasePending()
            val intent = assertNotNull(submit(escrow))
            val id = commandFor(intent)

            assertRejected("never deleted") { jdbc.sql("DELETE FROM device_commands WHERE id = :id").param("id", id).update() }
            assertRejected("immutable") {
                jdbc.sql("UPDATE device_commands SET command = 'x'::bytea WHERE id = :id").param("id", id).update()
            }
            assertRejected("immutable") {
                jdbc.sql("UPDATE device_commands SET expires_at = expires_at + interval '1 minute' WHERE id = :id").param("id", id).update()
            }
            assertRejected("cannot start now") {
                jdbc.sql("UPDATE device_commands SET started_at = now() WHERE id = :id").param("id", id).update()
            }
            assertRejected("already has a result, or was never delivered") {
                jdbc
                    .sql("UPDATE device_commands SET result_status = 'FAILED', reported_at = now() WHERE id = :id")
                    .param("id", id)
                    .update()
            }
            val other = submitDirect()
            assertRejected("device_commands_one_open") { insertCommand(other.id, phone.uuid) }

            assertRejected("delivery times are set by the database") {
                jdbc.sql("UPDATE device_commands SET state = 'EXPIRED', delivered_at = now() WHERE id = :id").param("id", id).update()
            }
            settlement.apply(intent.id, Observation.NoAnswer("lost track"), "test")
            approvals.approve(
                approvals
                    .request(
                        "PAYOUT_NOT_EXECUTED",
                        mapOf("intentId" to intent.id.toString(), "evidence" to "history"),
                        "x",
                        "user:maker-$tag",
                    ).id,
                "user:checker-$tag",
            )
            assertRejected("settled payout or an unassigned device") {
                jdbc.sql("UPDATE device_commands SET state = 'DELIVERED' WHERE id = :id").param("id", id).update()
            }
            assertEquals(204, call(phone, "GET", NEXT).statusCode(), "a payout operators settled is never delivered")
            assertRejected("another wallet") {
                approvals.approve(
                    approvals
                        .request("ASSIGN_PAYOUT_DEVICE", mapOf("wallet" to "other-wallet", "deviceId" to phone.id), "x", "user:maker-$tag")
                        .id,
                    "user:checker-$tag",
                )
            }

            devices.quarantine(phone.uuid, "test", "test")
            assertRejected("ACTIVE device with a valid integrity ticket") {
                jdbc.sql("UPDATE device_commands SET state = 'DELIVERED' WHERE id = :id").param("id", id).update()
            }
            assertRejected("ASSIGN_PAYOUT_DEVICE") {
                jdbc
                    .sql(
                        "INSERT INTO payout_device_assignments (id, wallet, device_id, approval_id, assigned_by) VALUES (gen_random_uuid(), :w, :d, gen_random_uuid(), 'me')",
                    ).param("w", WALLET)
                    .param("d", phone.uuid)
                    .update()
            }
        }

        @Test
        @Tag("security")
        fun `a command is only created for a submitted payout, to its wallet's phone, with its amount and recipient`() {
            val phone = payoutPhone()
            val stranger = enrol()
            val escrow = releasePending()
            val intent = submitDirect(escrow)
            assertRejected("assigned device") { insertCommand(intent.id, stranger.uuid) }
            assertRejected("amount and recipient") { insertCommand(intent.id, phone.uuid, amount = 1) }
            assertRejected("amount and recipient") { insertCommand(intent.id, phone.uuid, recipient = number()) }
            tx.execute { intents.markUnknown(intent.id, "test", "lost track") }
            assertRejected("SUBMITTED payment intent") { insertCommand(intent.id, phone.uuid) }

            // A number whose debit SMS could never be matched is refused before anything is queued.
            val unmatchable = releasePending("0712345678")
            val refused = intents.find(assertNotNull(prepare(unmatchable)).id)
            assertEquals(IntentStatus.FAILED, worker.execute(refused))
            assertEquals(
                0,
                jdbc
                    .sql(
                        "SELECT count(*) FROM device_commands WHERE intent_id = :i",
                    ).param("i", refused.id)
                    .query(Long::class.java)
                    .single(),
            )
        }

        /** A SUBMITTED payout intent for a fresh escrow, without asking the gateway to queue it. */
        private fun submitDirect(escrow: EscrowView = releasePending()): PaymentIntent =
            tx.execute {
                val created =
                    intents.createPayout(
                        NewPayout(escrow.id, PayoutKind.RELEASE, net, provider, PayoutDestination(escrow.payoutDestination)),
                        "test",
                    )
                intents.markSubmitted(created.id, "test").also { escrows.payoutSubmitted(escrow.id, it.id, provider, "test") }
            }

        private fun insertCommand(
            intentId: UUID,
            device: UUID,
            amount: Long = net.centimes,
            recipient: String? = null,
        ) {
            val intent = intents.find(intentId)
            jdbc
                .sql(
                    """
                    INSERT INTO device_commands (id, device_id, wallet, type, intent_id, amount, recipient, fee_reserve,
                                                 command, signature, issued_at, expires_at, state)
                    VALUES (gen_random_uuid(), :device, :wallet, 'PAYOUT', :intent, :amount, :recipient, 0,
                            '\x7b7d'::bytea, '\x3006020101020101'::bytea, now(), now() + interval '5 minutes', 'QUEUED')
                    """.trimIndent(),
                ).param("device", device)
                .param("wallet", WALLET)
                .param("intent", intentId)
                .param("amount", amount)
                .param("recipient", recipient ?: intent.destination.value.removePrefix("telebirr:"))
                .update()
        }

        companion object {
            const val WALLET = "gateway-test"
            private const val NEXT = "/device/v1/commands/next"
            private val COMMAND_KEYS: KeyPair = TestAttestation.ecKeys()
            private val MENU_SCRIPT_VERSION: String =
                JsonMapper().readTree(ClassPathResource("menu-scripts/telebirr.json").contentAsByteArray)["version"].asInt().toString()

            @JvmStatic
            @DynamicPropertySource
            fun commandKey(registry: DynamicPropertyRegistry) {
                registry.add("devices.command-key.private-key") { Base64.getEncoder().encodeToString(COMMAND_KEYS.private.encoded) }
            }
        }
    }
