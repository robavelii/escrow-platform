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
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.containers.BindMode
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.MountableFile
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.io.path.absolutePathString
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Point-in-time recovery (roadmap 5.2, drills/README.md), with the staging primary's configuration and the restore
 * script operators use (infra/staging/postgres/restore-entrypoint.sh).
 *
 * A base backup is taken as bin/pg-backup takes it, batch A of escrows is written, the moment is noted, batch B is
 * written, and the WAL is archived. A fresh server restores the backup and replays the archive to that moment. Passes
 * when it holds exactly batch A (the escrows, their ledger and audit trail) and nothing of batch B, and drills/verify.sql
 * is clean.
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
class PointInTimeRestoreDrill
    @Autowired
    constructor(
        private val escrows: EscrowService,
        private val jdbc: JdbcClient,
    ) {
        private val verifySql = File(System.getProperty("drill.verify-sql") ?: error("run with ./gradlew drill"))

        @Test
        fun `a base backup and the WAL archive restore the database as it was at a chosen moment`() {
            exec(PRIMARY, "sh", "-c", "set -o pipefail; pg_basebackup -U $USER -D - -Ft -X fetch -c fast | gzip > /backups/base.tar.gz")

            val batchA = (1..10).map { funded() }
            val target = jdbc.sql("SELECT now()::text").query(String::class.java).single()
            val expected = FINGERPRINT.map { fingerprint(jdbc, it) }
            Thread.sleep(1500)
            val batchB = (1..10).map { funded() }
            // Close the current WAL segment and wait until it is archived: everything written is then in the archive.
            val last = jdbc.sql("SELECT pg_walfile_name(pg_switch_wal())").query(String::class.java).single()
            val deadline = Instant.now().plusSeconds(60)
            while (jdbc.sql("SELECT coalesce(last_archived_wal, '') FROM pg_stat_archiver").query(String::class.java).single() < last) {
                check(Instant.now() < deadline) { "$last was not archived within a minute" }
                Thread.sleep(200)
            }

            val restored =
                GenericContainer("postgres:17-alpine")
                    .withFileSystemBind(BACKUPS.absolutePathString(), "/backups", BindMode.READ_WRITE)
                    .withFileSystemBind(ARCHIVE.absolutePathString(), "/wal-archive", BindMode.READ_WRITE)
                    .withEnv(mapOf("BACKUP" to "/backups/base.tar.gz", "TARGET_TIME" to target))
                    .withCopyFileToContainer(MountableFile.forHostPath(CONFIG.path), "/etc/postgresql")
                    .withCreateContainerCmdModifier {
                        it.withEntrypoint("/bin/sh", "/etc/postgresql/restore-entrypoint.sh")
                    }.withExposedPorts(5432)
                    .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 1))
                    .withStartupTimeout(Duration.ofMinutes(3))
            restored.start()
            try {
                val copy =
                    JdbcClient.create(
                        DriverManagerDataSource(
                            "jdbc:postgresql://${restored.host}:${restored.getMappedPort(5432)}/escrow",
                            USER,
                            PASSWORD,
                        ),
                    )
                assertEquals(expected, FINGERPRINT.map { fingerprint(copy, it) }, "the restored database is not the one at $target")
                val present =
                    copy
                        .sql("SELECT id FROM escrows")
                        .query(UUID::class.java)
                        .list()
                        .toSet()
                assertTrue(present.containsAll(batchA), "batch A, written before $target, must be restored")
                assertTrue(present.none { it in batchB }, "batch B, written after $target, must not be")
                val violations =
                    copy
                        .sql(verifySql.readText().trim().removeSuffix(";"))
                        .query { rs, _ -> "${rs.getString(1)} ${rs.getString(2)}: ${rs.getString(3)}" }
                        .list()
                assertTrue(violations.isEmpty(), "drills/verify.sql on the restored copy:\n" + violations.joinToString("\n"))
                println("restore drill passed: recovered to $target with batch A and none of batch B; verify.sql clean")
            } finally {
                restored.stop()
            }
        }

        private fun funded(): UUID {
            val buyer = "user:${UUID.randomUUID()}"
            val seller = "user:${UUID.randomUUID()}"
            val escrow =
                escrows.create(
                    NewAgreement(
                        buyerId = buyer,
                        sellerId = seller,
                        amount = Money.parse("750.00"),
                        feeBasisPoints = 100,
                        feePayer = FeePayer.SELLER,
                        description = "Restore drill",
                        deliveryDeadline = Instant.now().plus(3, ChronoUnit.DAYS),
                        inspectionHours = 48,
                        termsVersion = "drill",
                        payoutDestination = "telebirr:09${Random.nextInt(10_000_000, 99_999_999)}",
                    ),
                    buyer,
                )
            escrows.accept(escrow.id, Party.BUYER, buyer)
            escrows.accept(escrow.id, Party.SELLER, seller)
            escrows.confirmDeposit(escrow.id, SimulatedProvider.NAME, "SIM-IN-${escrow.id}", Money.parse("750.00"), "system:drill")
            return escrow.id
        }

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

        companion object {
            private const val USER = "escrow_migrator"
            private const val PASSWORD = "drill"
            private val CONFIG = File(System.getProperty("drill.postgres-config") ?: "../infra/staging/postgres")

            /** The containers run Postgres as uid 70, which must read and write both directories. */
            private val OPEN = PosixFilePermissions.fromString("rwxrwxrwx")
            private val BACKUPS = Files.createTempDirectory("drill-backups").also { Files.setPosixFilePermissions(it, OPEN) }
            private val ARCHIVE = Files.createTempDirectory("drill-wal").also { Files.setPosixFilePermissions(it, OPEN) }

            /** What must come back exactly as it was at the target moment. */
            private val FINGERPRINT =
                listOf(
                    "SELECT count(*), coalesce(sum(amount), 0) FROM ledger_entries",
                    "SELECT count(*) FROM ledger_transactions",
                    "SELECT state, count(*) FROM escrows GROUP BY state ORDER BY state",
                    "SELECT count(*), max(global_seq) FROM audit_events",
                    "SELECT md5(string_agg(entity_type || entity_id || last_seq || last_hash, ',' ORDER BY entity_type, entity_id)) FROM audit_chain_heads",
                )

            /** The staging primary, archiving to a directory the restore can read. */
            private val PRIMARY: GenericContainer<*> =
                GenericContainer("postgres:17-alpine")
                    .withEnv(mapOf("POSTGRES_DB" to "escrow", "POSTGRES_USER" to USER, "POSTGRES_PASSWORD" to PASSWORD))
                    .withCopyFileToContainer(MountableFile.forHostPath(CONFIG.path), "/etc/postgresql")
                    .withFileSystemBind(ARCHIVE.absolutePathString(), "/wal-archive", BindMode.READ_WRITE)
                    .withFileSystemBind(BACKUPS.absolutePathString(), "/backups", BindMode.READ_WRITE)
                    .withCommand("postgres", "-c", "config_file=/etc/postgresql/primary.conf")
                    .withExposedPorts(5432)
                    .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 2))

            private fun exec(
                container: GenericContainer<*>,
                vararg command: String,
            ) = container.execInContainer(*command).also { check(it.exitCode == 0) { "${command.joinToString(" ")}: ${it.stderr}" } }

            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) {
                PRIMARY.start()
                registry.add("spring.datasource.url") { "jdbc:postgresql://${PRIMARY.host}:${PRIMARY.getMappedPort(5432)}/escrow" }
                registry.add("spring.datasource.username") { USER }
                registry.add("spring.datasource.password") { PASSWORD }
            }
        }
    }
