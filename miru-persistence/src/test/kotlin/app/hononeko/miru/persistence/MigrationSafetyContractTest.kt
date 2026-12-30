package app.hononeko.miru.persistence

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.name
import kotlin.io.path.readText

private const val CONCURRENT_INDEX_ENFORCEMENT_START_VERSION = 83
private val VERSION_PREFIX_REGEX = Regex("""^V(\d+)__.*\.sql$""")
private val CREATE_TABLE_REGEX =
    Regex("""(?is)\bCREATE\s+TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?(?:["`]?[a-z0-9_]+["`]?\.)?["`]?([a-z0-9_]+)["`]?""")
private val INSERT_ON_CONFLICT_REGEX =
    Regex(
        """(?is)\bINSERT\s+INTO\s+(?:["`]?[a-z0-9_]+["`]?\.)?["`]?([a-z0-9_]+)["`]?[^;]*?\bON\s+CONFLICT\b""",
    )
private val CREATE_INDEX_REGEX =
    Regex(
        """(?is)\bCREATE\s+(UNIQUE\s+)?INDEX\s+(CONCURRENTLY\s+)?(?:IF\s+NOT\s+EXISTS\s+)?""" +
            """["`]?[a-z0-9_]+["`]?\s+ON\s+(?:["`]?[a-z0-9_]+["`]?\.)?["`]?([a-z0-9_]+)["`]?""",
    )

/**
 * Static safety invariants over every Flyway SQL migration in `sqlite/` and `postgres/`.
 *
 * Prevents recurring production upgrade failures before any RC is cut:
 * 1. Exact SQLite <-> PostgreSQL migration filename parity.
 * 2. No `ON CONFLICT` against pre-existing tables (which fails with PG SQLState `42P10` if a
 *    migrated/restored database lacks the expected constraint — use `WHERE NOT EXISTS` instead).
 * 3. Every PostgreSQL V83+ index added to a pre-existing table must use `CONCURRENTLY` with a
 *    sibling `.sql.conf` containing `executeInTransaction=false`.
 */
class MigrationSafetyContractTest :
    FunSpec({
        fun migrationDir(dialect: String): Path {
            val candidates =
                listOf(
                    Path.of("src/main/resources/db/migration/$dialect"),
                    Path.of("miru-persistence/src/main/resources/db/migration/$dialect"),
                )
            return candidates.first { Files.isDirectory(it) }
        }

        fun sqlFiles(dir: Path): List<Path> =
            Files.list(dir).use { stream ->
                stream
                    .filter { Files.isRegularFile(it) && it.name.endsWith(".sql") }
                    .sorted(Comparator.comparing { it.name })
                    .toList()
            }

        fun stripSqlComments(sql: String): String =
            sql
                .replace(Regex("""--[^\r\n]*"""), "")
                .replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "")

        test("sqlite and postgres migration directories contain identical SQL filenames") {
            val sqliteNames = sqlFiles(migrationDir("sqlite")).map { it.name }
            val postgresNames = sqlFiles(migrationDir("postgres")).map { it.name }
            postgresNames shouldContainExactly sqliteNames
        }

        test("SQL migrations never use ON CONFLICT against pre-existing tables") {
            val violations = mutableListOf<String>()
            for (dialect in listOf("sqlite", "postgres")) {
                for (file in sqlFiles(migrationDir(dialect))) {
                    val sql = stripSqlComments(file.readText())
                    val createdTables =
                        CREATE_TABLE_REGEX
                            .findAll(sql)
                            .map { it.groupValues[1].lowercase() }
                            .toSet()
                    for (match in INSERT_ON_CONFLICT_REGEX.findAll(sql)) {
                        val targetTable = match.groupValues[1].lowercase()
                        if (targetTable !in createdTables) {
                            violations +=
                                "$dialect/${file.name}: INSERT INTO $targetTable uses ON CONFLICT on a pre-existing " +
                                "table (use WHERE NOT EXISTS instead so constraint-drifted DBs never fail with 42P10)"
                        }
                    }
                }
            }
            withClue(violations.joinToString("\n")) {
                violations.shouldBeEmpty()
            }
        }

        test("PostgreSQL V83+ indexes on pre-existing tables use CONCURRENTLY with executeInTransaction=false") {
            val pgDir = migrationDir("postgres")
            val violations = mutableListOf<String>()
            for (file in sqlFiles(pgDir)) {
                val version = VERSION_PREFIX_REGEX.matchEntire(file.name)?.groupValues?.get(1)?.toIntOrNull() ?: continue
                if (version < CONCURRENT_INDEX_ENFORCEMENT_START_VERSION) continue

                val sql = stripSqlComments(file.readText())
                val createdTables =
                    CREATE_TABLE_REGEX
                        .findAll(sql)
                        .map { it.groupValues[1].lowercase() }
                        .toSet()
                var createsIndexOnExistingTable = false
                for (match in CREATE_INDEX_REGEX.findAll(sql)) {
                    val isConcurrent = match.groupValues[2].isNotBlank()
                    val targetTable = match.groupValues[3].lowercase()
                    if (targetTable !in createdTables) {
                        createsIndexOnExistingTable = true
                        if (!isConcurrent) {
                            violations +=
                                "postgres/${file.name}: CREATE INDEX on pre-existing table '$targetTable' must use CONCURRENTLY"
                        }
                    }
                }
                if (createsIndexOnExistingTable) {
                    val confFile = pgDir.resolve("${file.name}.conf")
                    if (!Files.isRegularFile(confFile) || !confFile.readText().contains("executeInTransaction=false")) {
                        violations +=
                            "postgres/${file.name}: missing ${file.name}.conf with executeInTransaction=false for CONCURRENTLY"
                    }
                }
            }
            withClue(violations.joinToString("\n")) {
                violations.shouldBeEmpty()
            }
            (sqlFiles(pgDir).size > 0) shouldBe true
        }
    })
