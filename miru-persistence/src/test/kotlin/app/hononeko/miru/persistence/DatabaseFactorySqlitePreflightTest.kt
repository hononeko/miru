package app.hononeko.miru.persistence

import app.hononeko.miru.config.DatabaseConfig
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

class DatabaseFactorySqlitePreflightTest :
    FunSpec({
        val posixSupported = FileSystems.getDefault().supportedFileAttributeViews().contains("posix")

        fun isRunningAsRoot(probeDir: Path): Boolean {
            if (!posixSupported) return false
            val locked = Files.createDirectory(probeDir.resolve("root-check"))
            val writable: Boolean
            try {
                Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("r-xr-xr-x"))
                writable = Files.isWritable(locked)
            } finally {
                Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rwx------"))
                Files.deleteIfExists(locked)
            }
            return writable
        }

        test("fails fast with actionable chown guidance when SQLite parent directory is read-only") {
            val root = Files.createTempDirectory("miru-sqlite-ro-dir-")
            try {
                if (!posixSupported || isRunningAsRoot(root)) return@test

                val dataDir = Files.createDirectory(root.resolve("data"))
                Files.setPosixFilePermissions(dataDir, PosixFilePermissions.fromString("r-xr-xr-x"))
                val dbPath = dataDir.resolve("miru.db")

                val error = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath.toString())).shouldBeLeft()
                assertSoftly(error) {
                    operation shouldBe "database_migrate"
                    message shouldContain dataDir.toAbsolutePath().normalize().toString()
                    message shouldContain dbPath.toAbsolutePath().normalize().toString()
                    message shouldContain "not writable"
                    message shouldContain "chown -R 10001:10001"
                    message shouldContain "chown -R 99:100"
                    message shouldNotContain "SQLITE_CANTOPEN"
                    message shouldNotContain ".miru-write-check-"
                }
            } finally {
                val dataDir = root.resolve("data")
                if (posixSupported && Files.exists(dataDir)) {
                    Files.setPosixFilePermissions(dataDir, PosixFilePermissions.fromString("rwx------"))
                }
                root.toFile().deleteRecursively()
            }
        }

        test("fails fast naming nearest read-only ancestor when creating nested SQLite parent directory fails") {
            val root = Files.createTempDirectory("miru-sqlite-ro-ancestor-")
            try {
                if (!posixSupported || isRunningAsRoot(root)) return@test

                val dataDir = Files.createDirectory(root.resolve("data"))
                Files.setPosixFilePermissions(dataDir, PosixFilePermissions.fromString("r-xr-xr-x"))
                val dbPath = dataDir.resolve("nested/sub/miru.db")

                val error = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath.toString())).shouldBeLeft()
                assertSoftly(error) {
                    operation shouldBe "database_migrate"
                    message shouldContain dataDir.toAbsolutePath().normalize().toString()
                    message shouldContain dbPath.toAbsolutePath().normalize().toString()
                    message shouldContain "chown -R 10001:10001"
                    message shouldContain "chown -R 99:100"
                    message shouldNotContain "SQLITE_CANTOPEN"
                }
            } finally {
                val dataDir = root.resolve("data")
                if (posixSupported && Files.exists(dataDir)) {
                    Files.setPosixFilePermissions(dataDir, PosixFilePermissions.fromString("rwx------"))
                }
                root.toFile().deleteRecursively()
            }
        }

        test("fails fast with actionable guidance when an existing SQLite database file is read-only or unreadable") {
            val root = Files.createTempDirectory("miru-sqlite-ro-file-")
            val dbPath = root.resolve("miru.db")
            try {
                if (!posixSupported || isRunningAsRoot(root)) return@test

                // Create a real migrated SQLite database first, then lock down permissions
                DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath.toString())).shouldBeRight().close()

                Files.setPosixFilePermissions(dbPath, PosixFilePermissions.fromString("r--r--r--"))
                val readOnlyError = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath.toString())).shouldBeLeft()
                assertSoftly(readOnlyError) {
                    operation shouldBe "database_migrate"
                    message shouldContain dbPath.toAbsolutePath().normalize().toString()
                    message shouldContain "not readable and writable"
                    message shouldContain "chown -R 10001:10001"
                    message shouldContain "chown -R 99:100"
                    message shouldNotContain "SQLITE_CANTOPEN"
                }

                Files.setPosixFilePermissions(dbPath, PosixFilePermissions.fromString("-w-------"))
                val writeOnlyError = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath.toString())).shouldBeLeft()
                assertSoftly(writeOnlyError) {
                    operation shouldBe "database_migrate"
                    message shouldContain dbPath.toAbsolutePath().normalize().toString()
                    message shouldContain "not readable and writable"
                }
            } finally {
                if (posixSupported && Files.exists(dbPath)) {
                    Files.setPosixFilePermissions(dbPath, PosixFilePermissions.fromString("rw-------"))
                }
                root.toFile().deleteRecursively()
            }
        }

        test("fails fast when an existing SQLite WAL sidecar file is read-only") {
            val root = Files.createTempDirectory("miru-sqlite-ro-wal-")
            val dbPath = root.resolve("miru.db")
            val walPath = Path.of("$dbPath-wal")
            try {
                if (!posixSupported || isRunningAsRoot(root)) return@test

                Files.write(dbPath, ByteArray(0))
                Files.write(walPath, ByteArray(0))
                Files.setPosixFilePermissions(walPath, PosixFilePermissions.fromString("r--r--r--"))

                val error = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath.toString())).shouldBeLeft()
                assertSoftly(error) {
                    operation shouldBe "database_migrate"
                    message shouldContain walPath.toAbsolutePath().normalize().toString()
                    message shouldContain "not readable and writable"
                    message shouldContain "chown -R 10001:10001"
                }
            } finally {
                if (posixSupported && Files.exists(walPath)) {
                    Files.setPosixFilePermissions(walPath, PosixFilePermissions.fromString("rw-------"))
                }
                root.toFile().deleteRecursively()
            }
        }

        test("fails fast when SQLite database path is a directory or its parent is a regular file") {
            val root = Files.createTempDirectory("miru-sqlite-invalid-kind-")
            try {
                val dirAsDb = Files.createDirectory(root.resolve("miru.db"))
                val dirError = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dirAsDb.toString())).shouldBeLeft()
                assertSoftly(dirError) {
                    operation shouldBe "database_migrate"
                    message shouldContain dirAsDb.toAbsolutePath().normalize().toString()
                    message shouldContain "is a directory, not a file"
                }

                val fileAsParent = Files.writeString(root.resolve("not-a-dir"), "plain file")
                val childDb = fileAsParent.resolve("miru.db")
                val parentError = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(childDb.toString())).shouldBeLeft()
                assertSoftly(parentError) {
                    operation shouldBe "database_migrate"
                    message shouldContain fileAsParent.toAbsolutePath().normalize().toString()
                    message shouldContain "is not a directory"
                }

                val nestedUnderFileDb = fileAsParent.resolve("nested/miru.db")
                val nestedAncestorError =
                    DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(nestedUnderFileDb.toString())).shouldBeLeft()
                assertSoftly(nestedAncestorError) {
                    operation shouldBe "database_migrate"
                    message shouldContain fileAsParent.toAbsolutePath().normalize().toString()
                    message shouldContain "is not a directory"
                    message shouldNotContain "chown"
                }
            } finally {
                root.toFile().deleteRecursively()
            }
        }

        test("preserves :memory:, file: URI, and writable file-backed SQLite behavior without leaving probe files") {
            val root = Files.createTempDirectory("miru-sqlite-ok-")
            try {
                DatabaseFactory.ensureSqlitePathWritable("   ").shouldBeRight()
                DatabaseFactory.ensureSqlitePathWritable(":memory:").shouldBeRight()
                DatabaseFactory.ensureSqlitePathWritable("file:preflight_mem?mode=memory&cache=shared").shouldBeRight()
                DatabaseFactory.ensureSqlitePathWritable("file:/nonexistent/uri/path.db?mode=ro").shouldBeRight()

                DatabaseFactory
                    .createAndMigrate(DatabaseConfig.Sqlite("file:preflight_mem_live?mode=memory&cache=shared"))
                    .shouldBeRight()
                    .close()

                val nestedDir = root.resolve("nested/data")
                val dbPath = nestedDir.resolve("miru.db")
                DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath.toString())).shouldBeRight().close()

                // Re-opening an already migrated writable database also passes pre-flight cleanly
                DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath.toString())).shouldBeRight().close()

                val leftoverProbes =
                    Files.list(nestedDir).use { stream ->
                        stream.filter { it.fileName.toString().startsWith(".miru-write-check-") }.toList()
                    }
                leftoverProbes.shouldBeEmpty()
            } finally {
                root.toFile().deleteRecursively()
            }
        }
    })
