package et.escrow.drills

import et.escrow.TestcontainersConfiguration
import et.escrow.escrow.EscrowService
import et.escrow.escrow.FeePayer
import et.escrow.escrow.NewAgreement
import et.escrow.escrow.Party
import et.escrow.payments.SimulatedProvider
import et.escrow.shared.Money
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.testcontainers.postgresql.PostgreSQLContainer
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Recovery drills (roadmap 5.2, drills/README.md), run with `./gradlew drill`.
 *
 * 1. Worker kill mid-payout: the real boot jar pays out escrows through a slow provider and is killed with SIGKILL
 *    while a payout is in flight, then started again. Nobody is paid twice, the payout that was in flight is never
 *    submitted again, every other escrow is paid, and drills/verify.sql finds nothing. The simulator's books die with
 *    the process, so nothing can confirm the in-flight payout afterwards: it must end UNKNOWN, for an operator. (A
 *    real provider remembers, and the resolver settles it from a lookup.)
 * 2. Restore: the database after drill 1 is dumped and restored into an empty one, which is consistent and identical;
 *    then the restored copy is tampered with, and drills/verify.sql must notice.
 */
@Tag("drill")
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
@Import(TestcontainersConfiguration::class)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class RecoveryDrills
    @Autowired
    constructor(
        private val escrows: EscrowService,
        private val jdbc: JdbcClient,
        private val postgres: PostgreSQLContainer,
    ) {
        private val jar = File(System.getProperty("drill.jar") ?: error("run with ./gradlew drill"))
        private val verifySql = File(System.getProperty("drill.verify-sql") ?: error("run with ./gradlew drill"))

        @Test
        @Order(1)
        fun `a payout worker killed mid-payout pays nobody twice and resubmits nothing`() {
            val ids = (1..ESCROWS).map { releasePending() }

            val first = start("first")
            // Mid-stream: some escrows already paid, one in flight.
            val killedWith =
                waitFor("payouts in flight", Duration.ofMinutes(3)) {
                    submitted().takeIf { it.isNotEmpty() && count("SUCCEEDED") >= 3 }
                }
            first.destroyForcibly().waitFor()
            val inFlight = submitted()
            println("killed with ${inFlight.size} payouts in flight (${killedWith.size} seen), ${count("SUCCEEDED")} paid")
            assertTrue(inFlight.isNotEmpty(), "the kill must land while a payout is in flight")

            val second = start("second")
            try {
                waitFor("every escrow settled or UNKNOWN", Duration.ofMinutes(5)) {
                    val open =
                        jdbc
                            .sql("SELECT count(*) FROM escrows WHERE id IN (:ids) AND state NOT IN ('RELEASED', 'PAYOUT_UNKNOWN')")
                            .param("ids", ids)
                            .query(Long::class.java)
                            .single()
                    true.takeIf { open == 0L }
                }
            } finally {
                second.destroyForcibly().waitFor()
            }

            // One intent per escrow: nothing was submitted a second time.
            assertEquals(ESCROWS.toLong(), jdbc.sql("SELECT count(*) FROM payment_intents").query(Long::class.java).single())
            // The payouts that were in flight are UNKNOWN, never FAILED and never paid again.
            val after =
                jdbc
                    .sql("SELECT id, status FROM payment_intents WHERE id IN (:ids)")
                    .param("ids", inFlight)
                    .query { rs, _ -> rs.getObject("id", UUID::class.java) to rs.getString("status") }
                    .list()
                    .toMap()
            assertEquals(inFlight.associateWith { "UNKNOWN" }, after)
            assertEquals(ESCROWS - inFlight.size, count("SUCCEEDED"))
            assertEquals(0, count("FAILED"))

            val violations = verify()
            assertTrue(violations.isEmpty(), "drills/verify.sql:\n" + violations.joinToString("\n"))
            println("drill passed: ${ESCROWS - inFlight.size} paid once, ${inFlight.size} UNKNOWN for an operator, verify.sql clean")
        }

        @Test
        @Order(2)
        fun `a restored backup is consistent and identical, and verify sql notices tampering`() {
            if (count("SUCCEEDED") == 0) releasePending()
            exec("pg_dump", "-U", postgres.username, "-d", postgres.databaseName, "-Fc", "-f", "/tmp/drill.dump")
            exec("createdb", "-U", postgres.username, RESTORED)
            exec("pg_restore", "-U", postgres.username, "-d", RESTORED, "--exit-on-error", "/tmp/drill.dump")
            val restored =
                JdbcClient.create(
                    DriverManagerDataSource(postgres.jdbcUrl.replaceAfterLast('/', RESTORED), postgres.username, postgres.password),
                )

            assertEquals(emptyList(), verify(restored), "drills/verify.sql on the restored database")
            for (query in FINGERPRINT) {
                assertEquals(fingerprint(jdbc, query), fingerprint(restored, query), "restored differs: $query")
            }

            // Tamper with the restored copy, bypassing the append-only triggers as only a superuser can.
            psql(
                RESTORED,
                "SET session_replication_role = replica;" +
                    "UPDATE audit_events SET actor = 'user:mallory' WHERE id = (SELECT id FROM audit_events ORDER BY global_seq LIMIT 1);" +
                    "UPDATE ledger_entries SET amount = amount + 1 WHERE id = (SELECT id FROM ledger_entries ORDER BY id LIMIT 1);",
            )
            val found = verify(restored).map { it.substringBefore(' ') }.toSet()
            assertTrue("audit_hash_mismatch" in found, "a rewritten audit event must be caught: $found")
            assertTrue("unbalanced_transaction" in found, "an altered ledger entry must be caught: $found")
            println("restore drill passed: restored copy clean and identical; tampering caught as $found")
        }

        private fun exec(vararg command: String) {
            val result = postgres.execInContainer(*command)
            check(result.exitCode == 0) { "${command.first()} failed: ${result.stderr}" }
        }

        private fun psql(
            database: String,
            sql: String,
        ) = exec("psql", "-U", postgres.username, "-d", database, "-v", "ON_ERROR_STOP=1", "-c", sql)

        private fun fingerprint(
            client: JdbcClient,
            query: String,
        ): List<String> =
            client
                .sql(query)
                .query {
                    rs,
                    _,
                    ->
                    (1..rs.metaData.columnCount).joinToString("|") { rs.getString(it) ?: "" }
                }.list()

        private fun releasePending(): UUID {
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
                        description = "Payout crash drill",
                        deliveryDeadline = Instant.now().plus(3, ChronoUnit.DAYS),
                        inspectionHours = 48,
                        termsVersion = "drill",
                        payoutDestination = "telebirr:09${Random.nextInt(10_000_000, 99_999_999)}",
                    ),
                    buyer,
                )
            escrows.accept(escrow.id, Party.BUYER, buyer)
            escrows.accept(escrow.id, Party.SELLER, seller)
            escrows.confirmDeposit(escrow.id, SimulatedProvider.NAME, "SIM-IN-${escrow.id}", Money.parse("1000.00"), "system:drill")
            escrows.confirmReceipt(escrow.id, buyer)
            return escrow.id
        }

        /** The boot jar against the drill's database, paying through a simulator that takes [LATENCY] per payout. */
        private fun start(name: String): Process {
            val log = File(jar.parentFile, "drill-payout-crash-$name.log")
            return ProcessBuilder(
                "java",
                "-jar",
                jar.absolutePath,
                "--server.port=0",
                "--spring.datasource.url=${postgres.jdbcUrl}",
                "--spring.datasource.username=${postgres.username}",
                "--spring.datasource.password=${postgres.password}",
                "--payments.simulated.enabled=true",
                "--payments.simulated.latency=$LATENCY",
                "--payments.payouts.initial-delay=PT1S",
                "--payments.payouts.interval=PT1S",
                "--payments.resolver.initial-delay=PT5S",
                "--payments.resolver.interval=PT5S",
                "--payments.resolver.stale-after=PT5S",
                "--escrow.timers.enabled=false",
                "--recon.enabled=false",
                "--payments.inbox.enabled=false",
                "--payments.deposit-claims.enabled=false",
                "--payments.device-deposits.enabled=false",
                "--payments.payout-verification.enabled=false",
            ).redirectErrorStream(true)
                .redirectOutput(log)
                .start()
        }

        private fun submitted(): List<UUID> =
            jdbc
                .sql("SELECT id FROM payment_intents WHERE status = 'SUBMITTED'")
                .query(UUID::class.java)
                .list()
                .filterNotNull()

        private fun count(status: String): Int =
            jdbc
                .sql("SELECT count(*) FROM payment_intents WHERE status = :status")
                .param("status", status)
                .query(Int::class.java)
                .single()

        private fun verify(client: JdbcClient = jdbc): List<String> =
            client
                .sql(verifySql.readText().trim().removeSuffix(";"))
                .query { rs, _ -> "${rs.getString(1)} ${rs.getString(2)}: ${rs.getString(3)}" }
                .list()

        private fun <T : Any> waitFor(
            what: String,
            timeout: Duration,
            check: () -> T?,
        ): T {
            val deadline = Instant.now().plus(timeout)
            while (Instant.now().isBefore(deadline)) {
                check()?.let { return it }
                Thread.sleep(200)
            }
            fail("timed out waiting for $what")
        }

        private companion object {
            const val ESCROWS = 30
            const val RESTORED = "drill_restored"

            /** What a restore must reproduce exactly: row counts, money, and the heads of every audit chain. */
            val FINGERPRINT =
                listOf(
                    "SELECT count(*), coalesce(sum(amount), 0) FROM ledger_entries",
                    "SELECT side, sum(amount) FROM ledger_entries GROUP BY side ORDER BY side",
                    "SELECT count(*) FROM ledger_transactions",
                    "SELECT state, count(*) FROM escrows GROUP BY state ORDER BY state",
                    "SELECT status, count(*) FROM payment_intents GROUP BY status ORDER BY status",
                    "SELECT count(*), max(global_seq) FROM audit_events",
                    "SELECT md5(string_agg(entity_type || entity_id || last_seq || last_hash, ',' ORDER BY entity_type, entity_id)) FROM audit_chain_heads",
                )
            val LATENCY: Duration = Duration.ofSeconds(2)
        }
    }
