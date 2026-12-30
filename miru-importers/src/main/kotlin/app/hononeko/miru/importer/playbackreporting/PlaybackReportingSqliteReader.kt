package app.hononeko.miru.importer.playbackreporting

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.port.PlaybackReportingFormat
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.sqlite.SQLiteConfig
import org.sqlite.SQLiteOpenMode
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.sql.SQLException

private const val SQLITE_READER_CACHE_SIZE_KIB = -16_000
private const val SQLITE_READER_MMAP_SIZE_BYTES = 134_217_728L
private const val TABLE_NAME_LOWER = "playbackactivity"
private const val TABLE_NAME_SQL = "\"PlaybackActivity\""
private val VIRTUAL_TABLE_SQL_REGEX = Regex("""^\s*create\s+virtual\s+table\b""", RegexOption.IGNORE_CASE)
private val WITHOUT_ROWID_REGEX = Regex("""\bwithout\s+rowid\b""", RegexOption.IGNORE_CASE)
private val REQUIRED_COLUMNS =
    listOf(
        "datecreated",
        "userid",
        "itemid",
        "itemtype",
        "itemname",
        "playduration",
    )
private val EXPECTED_COLUMNS =
    listOf(
        "datecreated" to "DateCreated",
        "userid" to "UserId",
        "itemid" to "ItemId",
        "itemtype" to "ItemType",
        "itemname" to "ItemName",
        "playbackmethod" to "PlaybackMethod",
        "clientname" to "ClientName",
        "devicename" to "DeviceName",
        "playduration" to "PlayDuration",
    )

internal class PlaybackReportingSqliteSession(
    private val conn: Connection,
    private val columns: Set<String>,
    private val withoutRowid: Boolean,
    private val queryTimeoutSeconds: Int = PLAYBACK_REPORTING_QUERY_TIMEOUT_SECONDS,
) : PlaybackReportingDataSession {
    override val format: PlaybackReportingFormat = PlaybackReportingFormat.SQLITE

    override suspend fun streamRows(
        warnings: MutableList<String>,
        onRowProgress: (rowsRead: Int, parseMalformedRows: Int) -> Unit,
        onRow: suspend (PlaybackReportingRow) -> Either<MiruError, Unit>,
    ): Either<MiruError, PlaybackReportingStreamSummary> =
        either {
            val job = currentCoroutineContext()[Job]
            val sql = buildSelectSql(columns, withoutRowid)
            var rowsRead = 0
            var malformedRows = 0
            try {
                withContext(Dispatchers.IO) {
                    conn.createStatement().use { stmt ->
                        stmt.queryTimeout = queryTimeoutSeconds
                        stmt.executeQuery(sql).use { rs ->
                            val cols = resolveColumnIndexes(rs)
                            while (rs.next()) {
                                job?.ensureActive()
                                rowsRead++
                                val row = readSqliteRow(rs, cols, rowsRead.toLong(), warnings)
                                if (row == null) malformedRows++
                                onRowProgress(rowsRead, malformedRows)
                                if (row != null) onRow(row).bind()
                            }
                        }
                    }
                }
            } catch (ex: SQLException) {
                raise(
                    MiruError.ValidationError(
                        message = "Failed to read Playback Reporting SQLite database: ${ex.message ?: "SQLite error"}",
                    ),
                )
            }
            PlaybackReportingStreamSummary(rowsRead = rowsRead, malformedRows = malformedRows)
        }

    private fun buildSelectSql(
        columns: Set<String>,
        withoutRowid: Boolean,
    ): String {
        val selectList =
            EXPECTED_COLUMNS.joinToString(", ") { (lower, canonical) ->
                when {
                    lower !in columns -> "NULL AS $lower"
                    lower == "playduration" -> "$canonical AS $lower"
                    else -> "SUBSTR(CAST($canonical AS TEXT), 1, $MAX_PLAYBACK_REPORTING_FIELD_LENGTH) AS $lower"
                }
            }
        val orderClause = if (withoutRowid) "" else " ORDER BY rowid ASC"
        return "SELECT $selectList FROM $TABLE_NAME_SQL$orderClause"
    }

    private fun resolveColumnIndexes(rs: ResultSet): PlaybackActivityColumnIndexes =
        PlaybackActivityColumnIndexes(
            dateIdx = rs.findColumn("datecreated"),
            userIdx = rs.findColumn("userid"),
            itemIdx = rs.findColumn("itemid"),
            typeIdx = rs.findColumn("itemtype"),
            nameIdx = rs.findColumn("itemname"),
            methodIdx = rs.findColumn("playbackmethod"),
            clientIdx = rs.findColumn("clientname"),
            deviceIdx = rs.findColumn("devicename"),
            durationIdx = rs.findColumn("playduration"),
        )

    private fun readSqliteRow(
        rs: ResultSet,
        cols: PlaybackActivityColumnIndexes,
        rowNumber: Long,
        warnings: MutableList<String>,
    ): PlaybackReportingRow? =
        Either
            .catch {
                PlaybackReportingRow(
                    rowNumber = rowNumber,
                    dateCreated = rs.readOptionalString(cols.dateIdx),
                    userId = rs.readOptionalString(cols.userIdx),
                    itemId = rs.readOptionalString(cols.itemIdx),
                    itemType = rs.readOptionalString(cols.typeIdx),
                    itemName = rs.readOptionalString(cols.nameIdx),
                    playbackMethod = rs.readOptionalString(cols.methodIdx),
                    clientName = rs.readOptionalString(cols.clientIdx),
                    deviceName = rs.readOptionalString(cols.deviceIdx),
                    playDurationSec = rs.readOptionalLong(cols.durationIdx),
                )
            }.fold(
                ifLeft = { ex ->
                    warnings.addBoundedPlaybackWarning(
                        "Malformed PlaybackActivity row #$rowNumber: ${ex.message ?: "parse error"}",
                    )
                    null
                },
                ifRight = { it },
            )

    private data class PlaybackActivityColumnIndexes(
        val dateIdx: Int,
        val userIdx: Int,
        val itemIdx: Int,
        val typeIdx: Int,
        val nameIdx: Int,
        val methodIdx: Int,
        val clientIdx: Int,
        val deviceIdx: Int,
        val durationIdx: Int,
    )

    override fun close() {
        Either.catch { conn.close() }.fold(ifLeft = {}, ifRight = {})
    }
}

/**
 * Hardened read-only SQLite reader for Jellyfin Playback Reporting Plugin (`playback_reporting.db`),
 * enforcing MRU-190 guardrails (`READONLY`, `immutable=1`, `query_only=ON`, `trusted_schema=OFF`,
 * rejecting virtual tables, bounded text reads, and 120s query timeout).
 */
object PlaybackReportingSqliteReader : PlaybackReportingDataSource {
    override fun open(file: Path): Either<MiruError.ValidationError, PlaybackReportingDataSession> =
        either {
            ensure(PlaybackReportingFormatDetector.hasSqliteMagicHeader(file)) {
                MiruError.ValidationError("Invalid SQLite database file")
            }

            val useImmutable = !hasCompanionJournalFiles(file)
            val config =
                SQLiteConfig().apply {
                    setReadOnly(true)
                    setOpenMode(SQLiteOpenMode.READONLY)
                    if (useImmutable) {
                        setOpenMode(SQLiteOpenMode.OPEN_URI)
                    }
                    setTempStore(SQLiteConfig.TempStore.FILE)
                    setCacheSize(SQLITE_READER_CACHE_SIZE_KIB)
                }

            val jdbcUrl = buildJdbcUrl(file, immutable = useImmutable)
            var conn: Connection? = null
            try {
                conn = DriverManager.getConnection(jdbcUrl, config.toProperties())
                applyDefensivePragmas(conn)
                Either
                    .catch {
                        conn.createStatement().use { stmt ->
                            stmt.queryTimeout = PLAYBACK_REPORTING_QUERY_TIMEOUT_SECONDS
                            stmt.execute("PRAGMA mmap_size = $SQLITE_READER_MMAP_SIZE_BYTES")
                        }
                    }.fold(ifLeft = {}, ifRight = {})
                val (columns, withoutRowid) = inspectPlaybackActivityTable(conn).bind()
                PlaybackReportingSqliteSession(conn = conn, columns = columns, withoutRowid = withoutRowid)
            } catch (ex: SQLException) {
                Either.catch { conn?.close() }.fold(ifLeft = {}, ifRight = {})
                raise(
                    MiruError.ValidationError(
                        message = "Failed to read Playback Reporting SQLite database: ${ex.message ?: "SQLite error"}",
                    ),
                )
            } catch (ex: Throwable) {
                Either.catch { conn?.close() }.fold(ifLeft = {}, ifRight = {})
                throw ex
            }
        }

    internal fun hasCompanionJournalFiles(file: Path): Boolean {
        val abs = file.toAbsolutePath()
        return Files.exists(Path.of("$abs-wal")) || Files.exists(Path.of("$abs-journal"))
    }

    internal fun buildJdbcUrl(
        file: Path,
        immutable: Boolean,
    ): String {
        val abs = file.toAbsolutePath()
        return if (immutable) {
            "jdbc:sqlite:${abs.toUri()}?mode=ro&immutable=1"
        } else {
            "jdbc:sqlite:$abs"
        }
    }

    private fun applyDefensivePragmas(conn: Connection) {
        conn.createStatement().use { stmt ->
            stmt.queryTimeout = PLAYBACK_REPORTING_QUERY_TIMEOUT_SECONDS
            stmt.execute("PRAGMA query_only = ON")
            stmt.execute("PRAGMA trusted_schema = OFF")
        }
    }

    private fun inspectPlaybackActivityTable(conn: Connection): Either<MiruError.ValidationError, Pair<Set<String>, Boolean>> =
        either {
            val presentDdls = linkedMapOf<String, String>()
            val virtualTables = mutableListOf<String>()
            conn.createStatement().use { stmt ->
                stmt.queryTimeout = PLAYBACK_REPORTING_QUERY_TIMEOUT_SECONDS
                stmt.executeQuery("SELECT name, sql FROM sqlite_master WHERE type = 'table'").use { rs ->
                    while (rs.next()) {
                        val name = rs.getString(1)?.lowercase() ?: continue
                        val ddl = rs.getString(2).orEmpty()
                        if (VIRTUAL_TABLE_SQL_REGEX.containsMatchIn(ddl)) {
                            virtualTables += name
                        }
                        presentDdls[name] = ddl
                    }
                }
            }
            ensure(virtualTables.isEmpty()) {
                MiruError.ValidationError(
                    message =
                        "Playback Reporting SQLite database contains unsupported virtual table(s): " +
                            virtualTables.sorted().joinToString(", "),
                )
            }
            val ddl =
                presentDdls[TABLE_NAME_LOWER]
                    ?: raise(
                        MiruError.ValidationError(
                            message = "Missing required Playback Reporting table: PlaybackActivity",
                        ),
                    )
            val columns = linkedSetOf<String>()
            conn.createStatement().use { stmt ->
                stmt.queryTimeout = PLAYBACK_REPORTING_QUERY_TIMEOUT_SECONDS
                stmt.executeQuery("PRAGMA table_info($TABLE_NAME_SQL)").use { rs ->
                    while (rs.next()) {
                        rs.getString("name")?.lowercase()?.let(columns::add)
                    }
                }
            }
            val missingColumns = REQUIRED_COLUMNS.filterNot { it in columns }
            ensure(missingColumns.isEmpty()) {
                MiruError.ValidationError(
                    message = "Missing required column(s) in PlaybackActivity: ${missingColumns.joinToString(", ")}",
                )
            }
            columns to WITHOUT_ROWID_REGEX.containsMatchIn(ddl)
        }
}

private fun ResultSet.readOptionalString(index: Int): String? {
    val raw = getString(index) ?: return null
    if (wasNull()) return null
    return PlaybackReportingParsers.boundedText(raw)
}

private fun ResultSet.readOptionalLong(index: Int): Long? {
    val raw = getString(index) ?: return null
    if (wasNull()) return null
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    trimmed.toLongOrNull()?.let { return it }
    val asDouble = trimmed.toDoubleOrNull()
    if (asDouble != null && asDouble.isFinite()) {
        return asDouble.toLong()
    }
    throw IllegalArgumentException("Invalid PlayDuration '$trimmed'")
}
