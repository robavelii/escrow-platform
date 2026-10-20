package et.escrow.drills

import et.escrow.escrow.EscrowService
import et.escrow.escrow.FeePayer
import et.escrow.escrow.NewAgreement
import et.escrow.escrow.Party
import et.escrow.payments.SimulatedProvider
import et.escrow.shared.Money
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.Network
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.MountableFile
import java.io.File
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Primary failover (roadmap 5.2, drills/README.md), on the staging database configuration itself
 * (infra/staging/postgres): a primary with synchronous replication to a hot standby, and the backend connected to both
 * with `targetServerType=primary`.
 *
 * The boot jar pays out escrows; mid-stream the primary is killed (`docker kill`) and the standby promoted. Passes when
 * the backend carries on against the new primary by itself, no payout committed before the kill is lost (synchronous
 * replication: RPO 0), nobody is paid twice, and drills/verify.sql is clean. The time from the kill to the first
 * payout committed on the new primary is printed as the drill's RTO.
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
class FailoverDrill
    @Autowired
    constructor(
        private val escrows: EscrowService,
        private val jdbc: JdbcClient,
    ) {
        private val jar = File(System.getProperty("drill.jar") ?: error("run with ./gradlew drill"))
        private val verifySql = File(System.getProperty("drill.verify-sql") ?: error("run with ./gradlew drill"))

        @Test
        fun `the standby takes over from a killed primary without losing or repeating a payout`() {
            val ids = (1..ESCROWS).map { releasePending() }
            val app = start()
            try {
                waitFor("payouts under way", Duration.ofMinutes(3)) { true.takeIf { succeeded() >= 5 } }
                val committedBeforeKill = succeededIds()
                val killedAt = Instant.now()
                PRIMARY.dockerClient.killContainerCmd(PRIMARY.containerId).exec()
                STANDBY.execInContainer("pg_ctl", "promote", "-D", "/var/lib/postgresql/data").also {
                    check(it.exitCode == 0) { "promote failed: ${it.stderr}" }
                }

                // RTO: until the backend completes a payout that started after the kill, on the new primary.
                waitFor("the backend paying through the new primary", Duration.ofMinutes(2)) {
                    true.takeIf {
                        jdbc
                            .sql("SELECT count(*) FROM payment_intents WHERE status = 'SUCCEEDED' AND submitted_at > :killed")
                            .param("killed", Timestamp.from(killedAt))
                            .query(Long::class.java)
                            .single() > 0
                    }
                }
                val rto = Duration.between(killedAt, Instant.now())
                // RPO: every payout that had succeeded on the old primary is on the new one.
                val lost = committedBeforeKill - succeededIds()
                assertTrue(lost.isEmpty(), "payouts committed before the kill are missing after failover: $lost")

                waitFor("every escrow paid", Duration.ofMinutes(4)) {
                    val open =
                        jdbc
                            .sql("SELECT count(*) FROM escrows WHERE id IN (:ids) AND state <> 'RELEASED'")
                            .param("ids", ids)
                            .query(Long::class.java)
                            .single()
                    true.takeIf { open == 0L }
                }
                assertEquals(ESCROWS.toLong(), jdbc.sql("SELECT count(*) FROM payment_intents").query(Long::class.java).single())
                assertEquals(ESCROWS, succeeded())
                val violations =
                    jdbc
                        .sql(verifySql.readText().trim().removeSuffix(";"))
                        .query { rs, _ -> "${rs.getString(1)} ${rs.getString(2)}: ${rs.getString(3)}" }
                        .list()
                assertTrue(violations.isEmpty(), "drills/verify.sql:\n" + violations.joinToString("\n"))
                println(
                    "failover drill passed: ${committedBeforeKill.size} paid before the kill, none lost; RTO ${rto.toSeconds()}s " +
                        "to the first payout on the new primary; $ESCROWS paid once each; verify.sql clean",
                )
            } finally {
                app.destroyForcibly().waitFor()
            }
        }

        private fun succeededIds(): Set<UUID> =
            jdbc
                .sql("SELECT id FROM payment_intents WHERE status = 'SUCCEEDED'")
                .query(UUID::class.java)
                .list()
                .filterNotNull()
                .toSet()

        private fun succeeded(): Int =
            jdbc.sql("SELECT count(*) FROM payment_intents WHERE status = 'SUCCEEDED'").query(Int::class.java).single()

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
                        description = "Failover drill",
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

        private fun start(): Process =
            ProcessBuilder(
                "java",
                "-jar",
                jar.absolutePath,
                "--server.port=0",
                "--spring.datasource.url=${url()}",
                "--spring.datasource.username=$USER",
                "--spring.datasource.password=$PASSWORD",
                // Fail fast on a dead primary and reconnect to the new one.
                "--spring.datasource.hikari.connection-timeout=5000",
                "--spring.datasource.hikari.validation-timeout=2000",
                "--payments.simulated.enabled=true",
                "--payments.simulated.latency=PT1S",
                "--payments.payouts.initial-delay=PT1S",
                "--payments.payouts.interval=PT1S",
                "--payments.resolver.initial-delay=PT5S",
                "--payments.resolver.interval=PT5S",
                "--payments.resolver.stale-after=PT5S",
                "--escrow.timers.enabled=false",
                "--recon.enabled=false",
                "--audit.anchors.enabled=false",
                "--payments.inbox.enabled=false",
                "--payments.deposit-claims.enabled=false",
                "--payments.device-deposits.enabled=false",
                "--payments.payout-verification.enabled=false",
            ).redirectErrorStream(true)
                .redirectOutput(File(jar.parentFile, "drill-failover.log"))
                .start()

        private fun <T : Any> waitFor(
            what: String,
            timeout: Duration,
            check: () -> T?,
        ): T {
            val deadline = Instant.now().plus(timeout)
            while (Instant.now().isBefore(deadline)) {
                runCatching(check).getOrNull()?.let { return it }
                Thread.sleep(250)
            }
            fail("timed out waiting for $what")
        }

        companion object {
            private const val ESCROWS = 40
            private const val USER = "escrow_migrator"
            private const val PASSWORD = "drill"
            private const val REPLICATION_PASSWORD = "drill-replication"
            private val CONFIG = File(System.getProperty("drill.postgres-config") ?: "../infra/staging/postgres")
            private val NETWORK: Network = Network.newNetwork()

            /** As compose.yml runs it, from the same files. */
            private val PRIMARY: GenericContainer<*> =
                GenericContainer("postgres:17-alpine")
                    .withNetwork(NETWORK)
                    .withNetworkAliases("postgres")
                    .withEnv(mapOf("POSTGRES_DB" to "escrow", "POSTGRES_USER" to USER, "POSTGRES_PASSWORD" to PASSWORD))
                    .withCopyFileToContainer(MountableFile.forHostPath(CONFIG.path), "/etc/postgresql")
                    .withTmpFs(mapOf("/wal-archive" to "rw,mode=1777"))
                    .withCommand("postgres", "-c", "config_file=/etc/postgresql/primary.conf")
                    .withExposedPorts(5432)
                    .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 2))

            private val STANDBY: GenericContainer<*> =
                GenericContainer("postgres:17-alpine")
                    .withNetwork(NETWORK)
                    .withNetworkAliases("postgres-standby")
                    .withEnv(mapOf("PRIMARY_HOST" to "postgres", "REPLICATION_PASSWORD" to REPLICATION_PASSWORD))
                    .withCopyFileToContainer(MountableFile.forHostPath(CONFIG.path), "/etc/postgresql")
                    .withTmpFs(mapOf("/wal-archive" to "rw,mode=1777"))
                    .withCreateContainerCmdModifier {
                        it.withUser("postgres").withEntrypoint("/bin/sh", "/etc/postgresql/standby-entrypoint.sh")
                    }.withExposedPorts(5432)
                    .waitingFor(Wait.forLogMessage(".*started streaming WAL.*", 1))

            private fun url() =
                "jdbc:postgresql://${PRIMARY.host}:${PRIMARY.getMappedPort(5432)},${STANDBY.host}:${STANDBY.getMappedPort(5432)}" +
                    "/escrow?targetServerType=primary"

            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) {
                PRIMARY.start()
                PRIMARY
                    .execInContainer(
                        "psql",
                        "-U",
                        USER,
                        "-d",
                        "escrow",
                        "-v",
                        "ON_ERROR_STOP=1",
                        "-v",
                        "password=$REPLICATION_PASSWORD",
                        "-f",
                        "/etc/postgresql/replication.sql",
                    ).also { check(it.exitCode == 0) { "replication.sql failed: ${it.stderr}" } }
                STANDBY.start()
                PRIMARY
                    .execInContainer("psql", "-U", USER, "-d", "escrow", "-v", "ON_ERROR_STOP=1", "-f", "/etc/postgresql/synchronous.sql")
                    .also { check(it.exitCode == 0) { "synchronous.sql failed: ${it.stderr}" } }
                // Synchronous: the standby must be the primary's synchronous standby before anything is written.
                Thread.sleep(1000)
                val sync =
                    PRIMARY.execInContainer("psql", "-U", USER, "-d", "escrow", "-Atc", "SELECT sync_state FROM pg_stat_replication")
                check(sync.stdout.trim() in setOf("sync", "quorum")) { "standby is not synchronous: '${sync.stdout.trim()}'" }
                registry.add("spring.datasource.url", ::url)
                registry.add("spring.datasource.username") { USER }
                registry.add("spring.datasource.password") { PASSWORD }
                registry.add("spring.datasource.hikari.connection-timeout") { "5000" }
            }
        }
    }
