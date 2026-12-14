package app.hononeko.miru.persistence

import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.repository.ExposedMediaServerRepository
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.nio.file.Files

class SqliteDatabaseBackupSnapshotPortTest :
    FunSpec({
        test("creates a verified VACUUM INTO snapshot while concurrent WAL writes succeed") {
            val dir = Files.createTempDirectory("miru-sqlite-backup-port-")
            val dbPath = dir.resolve("miru.db")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath.toString())).shouldBeRight()
            try {
                val repo = ExposedMediaServerRepository(handle)
                val port = SqliteDatabaseBackupSnapshotPort(sqlitePath = dbPath, writeGate = handle.writeGate)

                // Seed initial row
                repo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-initial",
                            name = "Home Plex",
                            slug = "home-plex",
                            serverType = "plex",
                            baseUrl = "http://plex.local:32400",
                            machineId = "machine-initial",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                val targetSnapshot = dir.resolve("snapshot.db")
                // Run snapshot creation concurrently with live writes against WAL DB
                coroutineScope {
                    val snapshotJob = async(Dispatchers.IO) { port.createSnapshot(targetSnapshot) }
                    val writeJobs =
                        (1..5).map { idx ->
                            async(Dispatchers.IO) {
                                repo.upsert(
                                    MediaServerRecord(
                                        id = "srv-concurrent-$idx",
                                        name = "Concurrent $idx",
                                        slug = "concurrent-$idx",
                                        serverType = "jellyfin",
                                        baseUrl = "http://jf-$idx.local:8096",
                                        machineId = "machine-$idx",
                                        createdAtMs = 2_000L + idx,
                                        updatedAtMs = 2_000L + idx,
                                    ),
                                )
                            }
                        }
                    val snapshotMeta = snapshotJob.await().shouldBeRight()
                    writeJobs.awaitAll().forEach { it.shouldBeRight() }

                    snapshotMeta.quickCheckOk shouldBe true
                    snapshotMeta.quickCheckMessage shouldBe "ok"
                    snapshotMeta.uncompressedSizeBytes shouldBeGreaterThan 0L
                    snapshotMeta.schemaVersion.shouldNotBeNull().isNotBlank() shouldBe true
                }

                // Re-verifying the standalone snapshot passes
                val verification = port.verifySnapshot(targetSnapshot).shouldBeRight()
                verification.quickCheckOk shouldBe true
                verification.schemaVersion.shouldNotBeNull().isNotBlank() shouldBe true

                // Measuring DB size returns positive byte count
                port.measureDatabaseBytes().shouldBeRight() shouldBeGreaterThan 0L

                // Corrupt snapshot file fails verification
                val corruptPath = dir.resolve("corrupt.db")
                Files.writeString(corruptPath, "not a sqlite database at all")
                val corruptResult = port.verifySnapshot(corruptPath)
                when (corruptResult) {
                    is arrow.core.Either.Left -> Unit
                    is arrow.core.Either.Right -> corruptResult.value.quickCheckOk shouldBe false
                }

                // Creating snapshot over an already-existing target fails cleanly
                port.createSnapshot(targetSnapshot).shouldBeLeft()
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }
    })
