package app.hononeko.miru.importer

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.sqlite.SQLiteConfig
import org.sqlite.SQLiteOpenMode
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.sql.SQLException

private val SQLITE_MAGIC_HEADER = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
private const val TAUTULLI_READER_CACHE_SIZE_KIB = -16_000
private const val TAUTULLI_READER_MMAP_SIZE_BYTES = 134_217_728L
private const val SECONDS_TIMESTAMP_THRESHOLD_SQL = 10_000_000_000L
internal const val TAUTULLI_QUERY_TIMEOUT_SECONDS = 120
internal const val MAX_TAUTULLI_USERS = 10_000
internal const val MAX_TAUTULLI_FIELD_LENGTH = 4_096
private val VIRTUAL_TABLE_SQL_REGEX = Regex("""^\s*create\s+virtual\s+table\b""", RegexOption.IGNORE_CASE)
private val WITHOUT_ROWID_REGEX = Regex("""\bwithout\s+rowid\b""", RegexOption.IGNORE_CASE)
private val PRIMARY_KEY_DESC_REGEX =
    Regex("""\bprimary\s+key\s*(?:desc\b|\(\s*["`\[]?id["`\]]?\s+desc\b)""", RegexOption.IGNORE_CASE)
private val REQUIRED_TABLES =
    listOf(
        "users",
        "session_history",
        "session_history_metadata",
        "session_history_media_info",
    )

internal data class TableSchemaMeta(
    val columns: Set<String>,
    val idGuaranteedUnique: Boolean,
    val idIsIntegerPrimaryKey: Boolean,
)

private enum class HistoryJoinTable(
    val tableName: String,
) {
    SESSION_HISTORY("session_history"),
    SESSION_HISTORY_METADATA("session_history_metadata"),
    SESSION_HISTORY_MEDIA_INFO("session_history_media_info"),
}

data class TautulliHistoryUserSummary(
    val externalUserId: String,
    val lastSeenAtMs: Long,
    val fallbackUsername: String?,
)

private data class HistoryColumnIndices(
    val id: Int,
    val referenceId: Int,
    val started: Int,
    val stopped: Int,
    val pausedCounter: Int,
    val viewOffset: Int,
    val watchedStatus: Int,
    val userId: Int,
    val user: Int,
    val ratingKey: Int,
    val mediaType: Int,
    val sectionId: Int,
    val player: Int,
    val product: Int,
    val platform: Int,
    val platformVersion: Int,
    val machineId: Int,
    val ipAddress: Int,
    val location: Int,
    val title: Int,
    val parentTitle: Int,
    val grandparentTitle: Int,
    val parentMediaIndex: Int,
    val mediaIndex: Int,
    val fullTitle: Int,
    val year: Int,
    val thumb: Int,
    val duration: Int,
    val transcodeDecision: Int,
    val videoDecision: Int,
    val audioDecision: Int,
    val transcodeHwDecoding: Int,
    val transcodeHwEncoding: Int,
    val videoCodec: Int,
    val audioCodec: Int,
    val videoResolution: Int,
    val streamVideoResolution: Int,
    val streamVideoCodec: Int,
    val streamAudioCodec: Int,
    val container: Int,
    val streamContainer: Int,
    val transcodeContainer: Int,
    val transcodeVideoCodec: Int,
    val transcodeAudioCodec: Int,
    val streamSubtitleDecision: Int,
    val subtitleCodec: Int,
    val streamSubtitleCodec: Int,
    val audioChannels: Int,
    val streamAudioChannels: Int,
    val videoDynamicRange: Int,
    val streamVideoDynamicRange: Int,
    val bandwidth: Int,
    val bitrate: Int,
    val live: Int,
) {
    companion object {
        fun resolve(rs: ResultSet): HistoryColumnIndices =
            HistoryColumnIndices(
                id = rs.findColumn("id"),
                referenceId = rs.findColumn("reference_id"),
                started = rs.findColumn("started"),
                stopped = rs.findColumn("stopped"),
                pausedCounter = rs.findColumn("paused_counter"),
                viewOffset = rs.findColumn("view_offset"),
                watchedStatus = rs.findColumn("watched_status"),
                userId = rs.findColumn("user_id"),
                user = rs.findColumn("user"),
                ratingKey = rs.findColumn("rating_key"),
                mediaType = rs.findColumn("media_type"),
                sectionId = rs.findColumn("section_id"),
                player = rs.findColumn("player"),
                product = rs.findColumn("product"),
                platform = rs.findColumn("platform"),
                platformVersion = rs.findColumn("platform_version"),
                machineId = rs.findColumn("machine_id"),
                ipAddress = rs.findColumn("ip_address"),
                location = rs.findColumn("location"),
                title = rs.findColumn("title"),
                parentTitle = rs.findColumn("parent_title"),
                grandparentTitle = rs.findColumn("grandparent_title"),
                parentMediaIndex = rs.findColumn("parent_media_index"),
                mediaIndex = rs.findColumn("media_index"),
                fullTitle = rs.findColumn("full_title"),
                year = rs.findColumn("year"),
                thumb = rs.findColumn("thumb"),
                duration = rs.findColumn("duration"),
                transcodeDecision = rs.findColumn("transcode_decision"),
                videoDecision = rs.findColumn("video_decision"),
                audioDecision = rs.findColumn("audio_decision"),
                transcodeHwDecoding = rs.findColumn("transcode_hw_decoding"),
                transcodeHwEncoding = rs.findColumn("transcode_hw_encoding"),
                videoCodec = rs.findColumn("video_codec"),
                audioCodec = rs.findColumn("audio_codec"),
                videoResolution = rs.findColumn("video_resolution"),
                streamVideoResolution = rs.findColumn("stream_video_resolution"),
                streamVideoCodec = rs.findColumn("stream_video_codec"),
                streamAudioCodec = rs.findColumn("stream_audio_codec"),
                container = rs.findColumn("container"),
                streamContainer = rs.findColumn("stream_container"),
                transcodeContainer = rs.findColumn("transcode_container"),
                transcodeVideoCodec = rs.findColumn("transcode_video_codec"),
                transcodeAudioCodec = rs.findColumn("transcode_audio_codec"),
                streamSubtitleDecision = rs.findColumn("stream_subtitle_decision"),
                subtitleCodec = rs.findColumn("subtitle_codec"),
                streamSubtitleCodec = rs.findColumn("stream_subtitle_codec"),
                audioChannels = rs.findColumn("audio_channels"),
                streamAudioChannels = rs.findColumn("stream_audio_channels"),
                videoDynamicRange = rs.findColumn("video_dynamic_range"),
                streamVideoDynamicRange = rs.findColumn("stream_video_dynamic_range"),
                bandwidth = rs.findColumn("bandwidth"),
                bitrate = rs.findColumn("bitrate"),
                live = rs.findColumn("live"),
            )
    }
}

/**
 * Streaming read-only session over a Tautulli / PlexPy SQLite database so imports stay bounded in memory.
 */
internal class TautulliSqliteSession(
    private val conn: Connection,
    private val tableColumns: Map<String, Set<String>>,
    private val tableSchemas: Map<String, TableSchemaMeta> = emptyMap(),
    private val queryTimeoutSeconds: Int = TAUTULLI_QUERY_TIMEOUT_SECONDS,
) : TautulliDataSession {
    override suspend fun readUsers(
        warnings: MutableList<String>,
    ): Either<MiruError.ValidationError, Pair<List<TautulliUserRow>, Int>> =
        runSqlite {
            val job = currentCoroutineContext()[Job]
            val userCols = tableColumns.getValue("users")
            val textColumns = setOf("user_id", "username", "friendly_name", "email", "thumb")
            val selectColumns =
                listOf("user_id", "username", "friendly_name", "email", "thumb", "is_admin")
                    .joinToString(", ") { col ->
                        when {
                            col !in userCols -> "NULL AS $col"
                            col in textColumns -> "SUBSTR(CAST($col AS TEXT), 1, $MAX_TAUTULLI_FIELD_LENGTH) AS $col"
                            else -> col
                        }
                    }
            val sql = "SELECT $selectColumns FROM users LIMIT ${MAX_TAUTULLI_USERS + 1}"
            val users = mutableListOf<TautulliUserRow>()
            var malformed = 0

            conn.createStatement().use { stmt ->
                stmt.queryTimeout = queryTimeoutSeconds
                stmt.executeQuery(sql).use { rs ->
                    val userIdIdx = rs.findColumn("user_id")
                    val usernameIdx = rs.findColumn("username")
                    val friendlyNameIdx = rs.findColumn("friendly_name")
                    val emailIdx = rs.findColumn("email")
                    val thumbIdx = rs.findColumn("thumb")
                    val isAdminIdx = rs.findColumn("is_admin")
                    var rowNum = 0
                    while (rs.next()) {
                        job?.ensureActive()
                        rowNum++
                        if (rowNum > MAX_TAUTULLI_USERS) {
                            throw TautulliLimitExceededException(
                                "Tautulli database exceeds maximum supported user count ($MAX_TAUTULLI_USERS)",
                            )
                        }
                        try {
                            users +=
                                TautulliUserRow(
                                    userId = rs.readOptionalString(userIdIdx),
                                    username = rs.readOptionalString(usernameIdx),
                                    friendlyName = rs.readOptionalString(friendlyNameIdx),
                                    email = rs.readOptionalString(emailIdx),
                                    thumb = rs.readOptionalString(thumbIdx),
                                    isAdmin = rs.readOptionalBooleanFlag(isAdminIdx),
                                )
                        } catch (ex: Exception) {
                            malformed++
                            warnings.addBoundedWarning("Malformed Tautulli user row #$rowNum: ${ex.message ?: "parse error"}")
                        }
                    }
                }
            }
            users to malformed
        }

    override suspend fun aggregateHistoryUsers(): Either<MiruError.ValidationError, List<TautulliHistoryUserSummary>> =
        runSqlite {
            val job = currentCoroutineContext()[Job]
            val sql =
                buildAggregateHistoryUsersSql(
                    shCols = tableColumns.getValue("session_history"),
                    shmCols = tableColumns.getValue("session_history_metadata"),
                )

            val summaries = mutableListOf<TautulliHistoryUserSummary>()
            conn.createStatement().use { stmt ->
                stmt.queryTimeout = queryTimeoutSeconds
                stmt.executeQuery(sql).use { rs ->
                    while (rs.next()) {
                        job?.ensureActive()
                        if (summaries.size >= MAX_TAUTULLI_USERS) {
                            throw TautulliLimitExceededException(
                                "Tautulli database exceeds maximum supported history user count ($MAX_TAUTULLI_USERS)",
                            )
                        }
                        val externalUserId =
                            rs.getString(1)?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_TAUTULLI_FIELD_LENGTH) ?: "unknown"
                        val lastSeenAtMs = rs.getLong(2)
                        val fallbackUsername =
                            rs.getString(3)?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_TAUTULLI_FIELD_LENGTH)
                        summaries +=
                            TautulliHistoryUserSummary(
                                externalUserId = externalUserId,
                                lastSeenAtMs = lastSeenAtMs,
                                fallbackUsername = fallbackUsername,
                            )
                    }
                }
            }
            summaries
        }

    private fun buildAggregateHistoryUsersSql(
        shCols: Set<String>,
        shmCols: Set<String>,
    ): String {
        val sh = "sh" to shCols
        val shm = "shm" to shmCols
        val idExpr = rawSelectExpr("id", listOf(sh))
        val startedExpr = rawSelectExpr("started", listOf(sh))
        val stoppedExpr = rawSelectExpr("stopped", listOf(sh))
        val userIdExpr = rawSelectExpr("user_id", listOf(sh))
        val userExpr = rawSelectExpr("user", listOf(sh))
        val ratingKeyExpr = rawSelectExpr("rating_key", listOf(sh, shm))
        val titleExpr = rawSelectExpr("title", listOf(shm))
        val fullTitleExpr = rawSelectExpr("full_title", listOf(shm))
        val joinMetadata =
            if ("id" in shCols && "id" in shmCols) {
                "LEFT JOIN session_history_metadata shm ON shm.id = sh.id"
            } else {
                "LEFT JOIN session_history_metadata shm ON 1 = 0"
            }
        return """
            SELECT
                SUBSTR(external_user_id, 1, $MAX_TAUTULLI_FIELD_LENGTH) AS external_user_id,
                MAX(stopped_ms) AS last_seen_at_ms,
                SUBSTR(MIN(fallback_username), 1, $MAX_TAUTULLI_FIELD_LENGTH) AS fallback_username
            FROM (
                SELECT
                    COALESCE(
                        NULLIF(TRIM(CAST(raw_user_id AS TEXT)), ''),
                        NULLIF(TRIM(CAST(raw_user AS TEXT)), ''),
                        'unknown'
                    ) AS external_user_id,
                    NULLIF(TRIM(CAST(raw_user AS TEXT)), '') AS fallback_username,
                    started_ms,
                    CASE
                        WHEN raw_stopped IS NULL OR TRIM(CAST(raw_stopped AS TEXT)) = '' THEN started_ms
                        WHEN CAST(raw_stopped AS INTEGER) <= 0 THEN started_ms
                        WHEN CAST(raw_stopped AS INTEGER) < $SECONDS_TIMESTAMP_THRESHOLD_SQL
                            THEN CAST(raw_stopped AS INTEGER) * 1000
                        ELSE CAST(raw_stopped AS INTEGER)
                    END AS stopped_ms
                FROM (
                    SELECT
                        $idExpr AS raw_id,
                        $startedExpr AS raw_started,
                        $stoppedExpr AS raw_stopped,
                        $userIdExpr AS raw_user_id,
                        $userExpr AS raw_user,
                        $ratingKeyExpr AS raw_rating_key,
                        $titleExpr AS raw_title,
                        $fullTitleExpr AS raw_full_title,
                        CASE
                            WHEN $startedExpr IS NULL OR TRIM(CAST($startedExpr AS TEXT)) = '' THEN 0
                            WHEN CAST($startedExpr AS INTEGER) <= 0 THEN 0
                            WHEN CAST($startedExpr AS INTEGER) < $SECONDS_TIMESTAMP_THRESHOLD_SQL
                                THEN CAST($startedExpr AS INTEGER) * 1000
                            ELSE CAST($startedExpr AS INTEGER)
                        END AS started_ms
                    FROM session_history sh
                    $joinMetadata
                )
                WHERE raw_id IS NOT NULL
                  AND (
                      TYPEOF(raw_id) IN ('integer', 'real')
                      OR (
                          TYPEOF(raw_id) = 'text'
                          AND TRIM(raw_id) != ''
                          AND NOT (TRIM(raw_id) GLOB '*[^0-9.+-]*')
                      )
                  )
                  AND TRIM(CAST(COALESCE(raw_rating_key, '') AS TEXT)) != ''
                  AND TRIM(
                      CAST(
                          COALESCE(
                              NULLIF(TRIM(CAST(raw_title AS TEXT)), ''),
                              raw_full_title,
                              ''
                          ) AS TEXT
                      )
                  ) != ''
                  AND started_ms > 0
                  AND (
                      TYPEOF(raw_started) IN ('integer', 'real')
                      OR (
                          TYPEOF(raw_started) = 'text'
                          AND TRIM(raw_started) != ''
                          AND NOT (TRIM(raw_started) GLOB '*[^0-9.+]*')
                      )
                  )
                  AND (
                      raw_stopped IS NULL
                      OR TRIM(CAST(raw_stopped AS TEXT)) = ''
                      OR TYPEOF(raw_stopped) IN ('integer', 'real')
                      OR (
                          TYPEOF(raw_stopped) = 'text'
                          AND NOT (TRIM(raw_stopped) GLOB '*[^0-9.+-]*')
                      )
                  )
            )
            WHERE stopped_ms >= started_ms
            GROUP BY external_user_id
            LIMIT ${MAX_TAUTULLI_USERS + 1}
        """.trimIndent()
    }

    /**
     * Streams history rows ordered so all rows sharing an effective group key (`reference_id` when positive, else `id`)
     * arrive contiguously in ascending `id` order.
     */
    override suspend fun streamHistoryGrouped(
        warnings: MutableList<String>,
        onRowProgress: (rowsRead: Int, parseMalformedRows: Int) -> Unit,
        onRow: suspend (TautulliHistoryRow) -> Either<MiruError, Unit>,
    ): Either<MiruError, HistoryStreamSummary> =
        either {
            val job = currentCoroutineContext()[Job]
            val shCols = tableColumns.getValue("session_history")
            val shmCols = tableColumns.getValue("session_history_metadata")
            val shmiCols = tableColumns.getValue("session_history_media_info")
            val sources =
                listOf(
                    "sh" to shCols,
                    "shm" to shmCols,
                    "shmi" to shmiCols,
                )

            val selectList = buildHistorySelectList(sources)
            val joinMetadata =
                if ("id" in shCols && "id" in shmCols) {
                    "LEFT JOIN session_history_metadata shm ON shm.id = sh.id"
                } else {
                    "LEFT JOIN session_history_metadata shm ON 1 = 0"
                }
            val joinMediaInfo =
                if ("id" in shCols && "id" in shmiCols) {
                    "LEFT JOIN session_history_media_info shmi ON shmi.id = sh.id"
                } else {
                    "LEFT JOIN session_history_media_info shmi ON 1 = 0"
                }
            val sql = buildStreamHistoryGroupedSql(shCols, selectList, joinMetadata, joinMediaInfo)

            var totalRead = 0
            var malformed = 0

            try {
                conn.createStatement().use { stmt ->
                    stmt.queryTimeout = queryTimeoutSeconds
                    stmt.executeQuery(sql).use { rs ->
                        val cols = HistoryColumnIndices.resolve(rs)
                        while (rs.next()) {
                            job?.ensureActive()
                            totalRead++
                            val parsed =
                                try {
                                    parseHistoryRow(rs, cols)
                                } catch (ex: Exception) {
                                    malformed++
                                    val idHint = Either.catch { rs.readOptionalString(cols.id) }.getOrNull() ?: "#$totalRead"
                                    warnings.addBoundedWarning(
                                        "Malformed Tautulli history row $idHint: ${ex.message ?: "parse error"}",
                                    )
                                    null
                                }
                            onRowProgress(totalRead, malformed)
                            if (parsed != null) {
                                onRow(parsed).bind()
                            }
                        }
                    }
                }
            } catch (ex: SQLException) {
                raise(
                    MiruError.ValidationError(
                        message = "Failed to read Tautulli SQLite database: ${ex.message ?: "SQLite error"}",
                    ),
                )
            }

            HistoryStreamSummary(historyRowsRead = totalRead, malformedRows = malformed)
        }

    private fun buildStreamHistoryGroupedSql(
        shCols: Set<String>,
        selectList: String,
        joinMetadata: String,
        joinMediaInfo: String,
    ): String {
        val shSchema = tableSchemas["session_history"]
        val hasId = "id" in shCols
        val hasReferenceId = "reference_id" in shCols
        if (hasId && hasReferenceId && shSchema?.idIsIntegerPrimaryKey == true) {
            if (!hasCrossRowReferenceId()) {
                return """
                    SELECT $selectList
                    FROM session_history sh
                    $joinMetadata
                    $joinMediaInfo
                    ORDER BY sh.id ASC
                """.trimIndent()
            }
            // Sort only narrow (group_key, id) keys inside a materialized CTE instead of sorting
            // all 54 joined text columns across session_history, metadata, and media_info, while
            // keeping an explicit outer ORDER BY so SQL guarantees final stream order.
            return """
                WITH ordered_ids AS MATERIALIZED (
                    SELECT sh.id AS sort_id,
                           CASE WHEN CAST(sh.reference_id AS INTEGER) > 0
                               THEN CAST(sh.reference_id AS INTEGER) ELSE sh.id END AS group_key
                    FROM session_history sh
                )
                SELECT $selectList
                FROM ordered_ids o
                CROSS JOIN session_history sh ON sh.id = o.sort_id
                $joinMetadata
                $joinMediaInfo
                ORDER BY o.group_key ASC, o.sort_id ASC
            """.trimIndent()
        }
        val orderClause =
            when {
                hasId && hasReferenceId ->
                    "ORDER BY CASE WHEN CAST(sh.reference_id AS INTEGER) > 0 " +
                        "THEN CAST(sh.reference_id AS INTEGER) ELSE CAST(sh.id AS INTEGER) END ASC, sh.id ASC"
                hasId -> "ORDER BY sh.id ASC"
                else -> ""
            }
        return """
            SELECT $selectList
            FROM session_history sh
            $joinMetadata
            $joinMediaInfo
            $orderClause
        """.trimIndent()
    }

    private fun hasCrossRowReferenceId(): Boolean =
        conn.createStatement().use { stmt ->
            stmt.queryTimeout = queryTimeoutSeconds
            stmt
                .executeQuery(
                    "SELECT 1 FROM session_history " +
                        "WHERE reference_id IS NOT NULL " +
                        "AND CAST(reference_id AS INTEGER) > 0 " +
                        "AND CAST(reference_id AS INTEGER) != id " +
                        "LIMIT 1",
                ).use { rs -> rs.next() }
        }

    override fun close() {
        Either.catch { conn.close() }.fold(ifLeft = {}, ifRight = {})
    }

    private inline fun <T> runSqlite(block: () -> T): Either<MiruError.ValidationError, T> =
        try {
            Either.Right(block())
        } catch (ex: TautulliLimitExceededException) {
            Either.Left(MiruError.ValidationError(message = ex.message ?: "Tautulli database limit exceeded"))
        } catch (ex: SQLException) {
            Either.Left(
                MiruError.ValidationError(
                    message = "Failed to read Tautulli SQLite database: ${ex.message ?: "SQLite error"}",
                ),
            )
        }
}

private class TautulliLimitExceededException(
    message: String,
) : RuntimeException(message)

/**
 * Opens Tautulli / PlexPy SQLite databases in read-only mode for streaming import.
 */
object TautulliSqliteReader : TautulliDataSource {
    override fun open(file: Path): Either<MiruError.ValidationError, TautulliDataSession> =
        either {
            validateSqliteHeader(file).bind()

            val useImmutable = !hasCompanionJournalFiles(file)
            val config =
                SQLiteConfig().apply {
                    setReadOnly(true)
                    setOpenMode(SQLiteOpenMode.READONLY)
                    if (useImmutable) {
                        setOpenMode(SQLiteOpenMode.OPEN_URI)
                    }
                    setTempStore(SQLiteConfig.TempStore.FILE)
                    setCacheSize(TAUTULLI_READER_CACHE_SIZE_KIB)
                }

            val jdbcUrl = buildJdbcUrl(file, immutable = useImmutable)
            var conn: Connection? = null
            try {
                conn = DriverManager.getConnection(jdbcUrl, config.toProperties())
                applyDefensivePragmas(conn)
                Either.catch {
                    conn.createStatement().use { stmt ->
                        stmt.queryTimeout = TAUTULLI_QUERY_TIMEOUT_SECONDS
                        stmt.execute("PRAGMA mmap_size = $TAUTULLI_READER_MMAP_SIZE_BYTES")
                    }
                }.fold(ifLeft = {}, ifRight = {})
                val tableSchemas = inspectRequiredTables(conn).bind()
                val tableColumns = tableSchemas.mapValues { (_, schema) -> schema.columns }
                validateUniqueHistoryJoinIds(conn, tableSchemas).bind()
                TautulliSqliteSession(conn = conn, tableColumns = tableColumns, tableSchemas = tableSchemas)
            } catch (ex: SQLException) {
                Either.catch { conn?.close() }.fold(ifLeft = {}, ifRight = {})
                raise(
                    MiruError.ValidationError(
                        message = "Failed to read Tautulli SQLite database: ${ex.message ?: "SQLite error"}",
                    ),
                )
            } catch (ex: Throwable) {
                Either.catch { conn?.close() }.fold(ifLeft = {}, ifRight = {})
                throw ex
            }
        }

    internal fun hasCompanionJournalFiles(file: Path): Boolean {
        val abs = file.toAbsolutePath()
        val walPath = Path.of("$abs-wal")
        val journalPath = Path.of("$abs-journal")
        return Files.exists(walPath) || Files.exists(journalPath)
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

    internal fun validateSqliteHeader(file: Path): Either<MiruError.ValidationError, Unit> =
        either {
            ensure(Files.exists(file) && Files.isRegularFile(file) && Files.isReadable(file)) {
                MiruError.ValidationError("Invalid SQLite database file")
            }
            val header =
                try {
                    Files.newInputStream(file).use { input ->
                        input.readNBytes(SQLITE_MAGIC_HEADER.size)
                    }
                } catch (_: Exception) {
                    raise(MiruError.ValidationError("Invalid SQLite database file"))
                }
            ensure(header.contentEquals(SQLITE_MAGIC_HEADER)) {
                MiruError.ValidationError("Invalid SQLite database file")
            }
        }

    private fun applyDefensivePragmas(conn: Connection) {
        conn.createStatement().use { stmt ->
            stmt.queryTimeout = TAUTULLI_QUERY_TIMEOUT_SECONDS
            stmt.execute("PRAGMA query_only = ON")
            stmt.execute("PRAGMA trusted_schema = OFF")
        }
    }

    private fun inspectRequiredTables(conn: Connection): Either<MiruError.ValidationError, Map<String, TableSchemaMeta>> =
        either {
            val presentTableDdls = linkedMapOf<String, String>()
            val virtualTables = mutableListOf<String>()
            conn.createStatement().use { stmt ->
                stmt.queryTimeout = TAUTULLI_QUERY_TIMEOUT_SECONDS
                stmt.executeQuery("SELECT name, sql FROM sqlite_master WHERE type = 'table'").use { rs ->
                    while (rs.next()) {
                        val name = rs.getString(1)?.lowercase() ?: continue
                        val ddl = rs.getString(2).orEmpty()
                        if (VIRTUAL_TABLE_SQL_REGEX.containsMatchIn(ddl)) {
                            virtualTables += name
                        }
                        presentTableDdls[name] = ddl
                    }
                }
            }
            ensure(virtualTables.isEmpty()) {
                MiruError.ValidationError(
                    message =
                        "Tautulli SQLite database contains unsupported virtual table(s): " +
                            virtualTables.sorted().joinToString(", "),
                )
            }
            val missingTables = REQUIRED_TABLES.filterNot { it in presentTableDdls }
            ensure(missingTables.isEmpty()) {
                MiruError.ValidationError(
                    message = "Missing required Tautulli table(s): ${missingTables.joinToString(", ")}",
                )
            }

            REQUIRED_TABLES.associateWith { tableName ->
                readTableSchemaMeta(conn, tableName, presentTableDdls[tableName].orEmpty())
            }
        }

    private fun validateUniqueHistoryJoinIds(
        conn: Connection,
        tableSchemas: Map<String, TableSchemaMeta>,
    ): Either<MiruError.ValidationError, Unit> =
        either {
            val tablesToValidate =
                HistoryJoinTable.entries.filter { table ->
                    val schema = tableSchemas[table.tableName] ?: return@filter false
                    "id" in schema.columns && !schema.idGuaranteedUnique
                }
            if (tablesToValidate.isEmpty()) return@either

            val unionSql =
                tablesToValidate.joinToString("\nUNION ALL\n") { table ->
                    "SELECT '${table.tableName}' AS table_name " +
                        "WHERE EXISTS (SELECT 1 FROM ${table.tableName} WHERE id IS NOT NULL GROUP BY id HAVING COUNT(*) > 1)"
                } + "\nLIMIT 1"
            val duplicateTableName =
                conn.createStatement().use { stmt ->
                    stmt.queryTimeout = TAUTULLI_QUERY_TIMEOUT_SECONDS
                    stmt.executeQuery(unionSql).use { rs ->
                        if (rs.next()) rs.getString(1) else null
                    }
                }
            ensure(duplicateTableName == null) {
                MiruError.ValidationError(
                    message =
                        "Tautulli SQLite table '$duplicateTableName' contains duplicate 'id' values; " +
                            "cannot safely join history tables",
                )
            }
        }

    private fun readTableSchemaMeta(
        conn: Connection,
        tableName: String,
        ddl: String,
    ): TableSchemaMeta {
        val columns = linkedSetOf<String>()
        var pkColumnCount = 0
        var idPkIndex = 0
        var idColumnType = ""
        conn.createStatement().use { stmt ->
            stmt.queryTimeout = TAUTULLI_QUERY_TIMEOUT_SECONDS
            stmt.executeQuery("PRAGMA table_info($tableName)").use { rs ->
                while (rs.next()) {
                    val name = rs.getString("name")?.lowercase() ?: continue
                    columns.add(name)
                    val pk = rs.getInt("pk")
                    if (pk <= 0) continue
                    pkColumnCount++
                    if (name == "id") {
                        idPkIndex = pk
                        idColumnType = rs.getString("type").orEmpty().trim()
                    }
                }
            }
        }
        val idIsSinglePk = pkColumnCount == 1 && idPkIndex == 1
        val idIsIntegerPrimaryKey =
            idIsSinglePk &&
                idColumnType.equals("INTEGER", ignoreCase = true) &&
                !WITHOUT_ROWID_REGEX.containsMatchIn(ddl) &&
                !PRIMARY_KEY_DESC_REGEX.containsMatchIn(ddl)
        val idGuaranteedUnique = idIsSinglePk || hasSingleColumnUniqueIdIndex(conn, tableName)
        return TableSchemaMeta(
            columns = columns,
            idGuaranteedUnique = idGuaranteedUnique,
            idIsIntegerPrimaryKey = idIsIntegerPrimaryKey,
        )
    }

    private fun hasSingleColumnUniqueIdIndex(
        conn: Connection,
        tableName: String,
    ): Boolean = readUniqueNonPartialIndexes(conn, tableName).any { isSingleColumnIdIndex(conn, it) }

    private fun readUniqueNonPartialIndexes(
        conn: Connection,
        tableName: String,
    ): List<String> =
        conn.querySqlite("PRAGMA index_list($tableName)") { rs ->
            buildList {
                while (rs.next()) {
                    if (rs.getInt("unique") == 1 && rs.getInt("partial") != 1) {
                        rs.getString("name")?.let(::add)
                    }
                }
            }
        }

    private fun <T> Connection.querySqlite(
        sql: String,
        block: (ResultSet) -> T,
    ): T =
        createStatement().use { stmt ->
            stmt.queryTimeout = TAUTULLI_QUERY_TIMEOUT_SECONDS
            stmt.executeQuery(sql).use(block)
        }

    private fun isSingleColumnIdIndex(
        conn: Connection,
        indexName: String,
    ): Boolean {
        val escaped = indexName.replace("'", "''")
        var colCount = 0
        var singleColName: String? = null
        var hasExpression = false
        conn.createStatement().use { stmt ->
            stmt.queryTimeout = TAUTULLI_QUERY_TIMEOUT_SECONDS
            stmt.executeQuery("PRAGMA index_info('$escaped')").use { rs ->
                while (rs.next()) {
                    colCount++
                    val cid = rs.getInt("cid")
                    val colName = rs.getString("name")?.lowercase()
                    if (cid < 0 || colName == null) {
                        hasExpression = true
                    } else {
                        singleColName = colName
                    }
                }
            }
        }
        return !hasExpression && colCount == 1 && singleColName == "id"
    }
}

private fun buildHistorySelectList(sources: List<Pair<String, Set<String>>>): String {
    val sh = sources[0]
    val shm = sources[1]
    val shmi = sources[2]
    val expressions =
        listOf(
            selectExpr("id", listOf(sh)),
            selectExpr("reference_id", listOf(sh)),
            selectExpr("started", listOf(sh)),
            selectExpr("stopped", listOf(sh)),
            selectExpr("paused_counter", listOf(sh)),
            selectExpr("view_offset", listOf(sh, shm)),
            selectExpr("watched_status", listOf(sh)),
            selectTextExpr("user_id", listOf(sh)),
            selectTextExpr("user", listOf(sh)),
            selectTextExpr("rating_key", listOf(sh, shm)),
            selectTextExpr("media_type", listOf(sh, shm)),
            selectTextExpr("section_id", listOf(sh, shm)),
            selectTextExpr("player", listOf(sh)),
            selectTextExpr("product", listOf(sh)),
            selectTextExpr("platform", listOf(sh)),
            selectTextExpr("platform_version", listOf(sh)),
            selectTextExpr("machine_id", listOf(sh)),
            selectTextExpr("ip_address", listOf(sh)),
            selectTextExpr("location", listOf(sh, shmi)),
            selectTextExpr("title", listOf(shm)),
            selectTextExpr("parent_title", listOf(shm)),
            selectTextExpr("grandparent_title", listOf(shm)),
            selectExpr("parent_media_index", listOf(shm)),
            selectExpr("media_index", listOf(shm)),
            selectTextExpr("full_title", listOf(shm)),
            selectExpr("year", listOf(shm)),
            selectTextExpr("thumb", listOf(shm)),
            selectExpr("duration", listOf(shm, sh)),
            selectTextExpr("transcode_decision", listOf(shmi)),
            selectTextExpr("video_decision", listOf(shmi)),
            selectTextExpr("audio_decision", listOf(shmi)),
            selectExpr("transcode_hw_decoding", listOf(shmi)),
            selectExpr("transcode_hw_encoding", listOf(shmi)),
            selectTextExpr("video_codec", listOf(shmi)),
            selectTextExpr("audio_codec", listOf(shmi)),
            selectTextExpr("video_resolution", listOf(shmi)),
            selectTextExpr("stream_video_resolution", listOf(shmi)),
            selectTextExpr("stream_video_codec", listOf(shmi)),
            selectTextExpr("stream_audio_codec", listOf(shmi)),
            selectTextExpr("container", listOf(shmi)),
            selectTextExpr("stream_container", listOf(shmi)),
            selectTextExpr("transcode_container", listOf(shmi)),
            selectTextExpr("transcode_video_codec", listOf(shmi)),
            selectTextExpr("transcode_audio_codec", listOf(shmi)),
            selectTextExpr("stream_subtitle_decision", listOf(shmi)),
            selectTextExpr("subtitle_codec", listOf(shmi)),
            selectTextExpr("stream_subtitle_codec", listOf(shmi)),
            selectExpr("audio_channels", listOf(shmi)),
            selectExpr("stream_audio_channels", listOf(shmi)),
            selectTextExpr("video_dynamic_range", listOf(shmi)),
            selectTextExpr("stream_video_dynamic_range", listOf(shmi)),
            selectExpr("bandwidth", listOf(shmi)),
            selectExpr("bitrate", listOf(shmi)),
            selectExpr("live", listOf(shm, sh)),
        )
    return expressions.joinToString(", ")
}

private fun rawSelectExpr(
    column: String,
    candidates: List<Pair<String, Set<String>>>,
): String {
    val matching = candidates.filter { (_, cols) -> column in cols }.map { (alias, _) -> "$alias.$column" }
    return when (matching.size) {
        0 -> "NULL"
        1 -> matching.first()
        else -> "COALESCE(${matching.joinToString(", ")})"
    }
}

private fun selectExpr(
    column: String,
    candidates: List<Pair<String, Set<String>>>,
): String = "${rawSelectExpr(column, candidates)} AS $column"

private fun selectTextExpr(
    column: String,
    candidates: List<Pair<String, Set<String>>>,
): String {
    val raw = rawSelectExpr(column, candidates)
    return if (raw == "NULL") {
        "NULL AS $column"
    } else {
        "SUBSTR(CAST($raw AS TEXT), 1, $MAX_TAUTULLI_FIELD_LENGTH) AS $column"
    }
}

private fun parseHistoryRow(
    rs: ResultSet,
    cols: HistoryColumnIndices,
): TautulliHistoryRow {
    val id = rs.readRequiredLong(cols.id, "id")
    return TautulliHistoryRow(
        id = id,
        referenceId = rs.readOptionalLenientLong(cols.referenceId, "reference_id"),
        started = rs.readOptionalStrictLong(cols.started, "started"),
        stopped = rs.readOptionalStrictLong(cols.stopped, "stopped"),
        pausedCounter = rs.readOptionalLenientLong(cols.pausedCounter, "paused_counter"),
        viewOffset = rs.readOptionalLenientLong(cols.viewOffset, "view_offset"),
        watchedStatus = rs.readOptionalLenientInt(cols.watchedStatus, "watched_status"),
        userId = rs.readOptionalString(cols.userId),
        user = rs.readOptionalString(cols.user),
        ratingKey = rs.readOptionalString(cols.ratingKey),
        mediaType = rs.readOptionalString(cols.mediaType),
        sectionId = rs.readOptionalString(cols.sectionId),
        player = rs.readOptionalString(cols.player),
        product = rs.readOptionalString(cols.product),
        platform = rs.readOptionalString(cols.platform),
        platformVersion = rs.readOptionalString(cols.platformVersion),
        machineId = rs.readOptionalString(cols.machineId),
        ipAddress = rs.readOptionalString(cols.ipAddress),
        location = rs.readOptionalString(cols.location),
        title = rs.readOptionalString(cols.title),
        parentTitle = rs.readOptionalString(cols.parentTitle),
        grandparentTitle = rs.readOptionalString(cols.grandparentTitle),
        parentMediaIndex = rs.readOptionalLenientInt(cols.parentMediaIndex, "parent_media_index"),
        mediaIndex = rs.readOptionalLenientInt(cols.mediaIndex, "media_index"),
        fullTitle = rs.readOptionalString(cols.fullTitle),
        year = rs.readOptionalLenientInt(cols.year, "year"),
        thumb = rs.readOptionalString(cols.thumb),
        duration = rs.readOptionalLenientLong(cols.duration, "duration"),
        transcodeDecision = rs.readOptionalString(cols.transcodeDecision),
        videoDecision = rs.readOptionalString(cols.videoDecision),
        audioDecision = rs.readOptionalString(cols.audioDecision),
        transcodeHwDecoding = rs.readOptionalLenientInt(cols.transcodeHwDecoding, "transcode_hw_decoding"),
        transcodeHwEncoding = rs.readOptionalLenientInt(cols.transcodeHwEncoding, "transcode_hw_encoding"),
        videoCodec = rs.readOptionalString(cols.videoCodec),
        audioCodec = rs.readOptionalString(cols.audioCodec),
        videoResolution = rs.readOptionalString(cols.videoResolution),
        streamVideoResolution = rs.readOptionalString(cols.streamVideoResolution),
        streamVideoCodec = rs.readOptionalString(cols.streamVideoCodec),
        streamAudioCodec = rs.readOptionalString(cols.streamAudioCodec),
        container = rs.readOptionalString(cols.container),
        streamContainer = rs.readOptionalString(cols.streamContainer),
        transcodeContainer = rs.readOptionalString(cols.transcodeContainer),
        transcodeVideoCodec = rs.readOptionalString(cols.transcodeVideoCodec),
        transcodeAudioCodec = rs.readOptionalString(cols.transcodeAudioCodec),
        streamSubtitleDecision = rs.readOptionalString(cols.streamSubtitleDecision),
        subtitleCodec = rs.readOptionalString(cols.subtitleCodec),
        streamSubtitleCodec = rs.readOptionalString(cols.streamSubtitleCodec),
        audioChannels = rs.readOptionalLenientInt(cols.audioChannels, "audio_channels"),
        streamAudioChannels = rs.readOptionalLenientInt(cols.streamAudioChannels, "stream_audio_channels"),
        videoDynamicRange = rs.readOptionalString(cols.videoDynamicRange),
        streamVideoDynamicRange = rs.readOptionalString(cols.streamVideoDynamicRange),
        bandwidth = rs.readOptionalLenientInt(cols.bandwidth, "bandwidth"),
        bitrate = rs.readOptionalLenientInt(cols.bitrate, "bitrate"),
        live = rs.readOptionalBooleanFlag(cols.live),
    )
}

private fun ResultSet.readOptionalString(colIndex: Int): String? {
    val raw = getObject(colIndex) ?: return null
    val trimmed = raw.toString().trim()
    if (trimmed.isEmpty()) return null
    return if (trimmed.length > MAX_TAUTULLI_FIELD_LENGTH) {
        trimmed.substring(0, MAX_TAUTULLI_FIELD_LENGTH)
    } else {
        trimmed
    }
}

private fun ResultSet.readRequiredLong(
    colIndex: Int,
    column: String,
): Long {
    val raw = getObject(colIndex) ?: error("Missing required '$column'")
    return parseNumericLong(raw, column) ?: error("Invalid integer '$column'")
}

private fun ResultSet.readOptionalStrictLong(
    colIndex: Int,
    column: String,
): Long? {
    val raw = getObject(colIndex) ?: return null
    if (raw is String && raw.isBlank()) return null
    return parseNumericLong(raw, column) ?: error("Invalid timestamp '$column'")
}

private fun ResultSet.readOptionalLenientLong(
    colIndex: Int,
    column: String,
): Long? {
    val raw = getObject(colIndex) ?: return null
    if (raw is String && raw.isBlank()) return null
    return parseNumericLong(raw, column)
}

private fun ResultSet.readOptionalLenientInt(
    colIndex: Int,
    column: String,
): Int? = readOptionalLenientLong(colIndex, column)?.toInt()

private fun ResultSet.readOptionalBooleanFlag(colIndex: Int): Boolean {
    val raw = getObject(colIndex) ?: return false
    return when (raw) {
        is Boolean -> raw
        is Number -> raw.toInt() != 0
        is String -> raw.trim().let { it == "1" || it.equals("true", ignoreCase = true) }
        else -> false
    }
}

private fun parseNumericLong(
    raw: Any,
    column: String,
): Long? =
    when (raw) {
        is Number -> raw.toLong()
        is String -> {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) {
                null
            } else {
                trimmed.toLongOrNull() ?: trimmed.toBigDecimalOrNull()?.toLong()
            }
        }
        else -> error("Unsupported type for '$column': ${raw::class.simpleName}")
    }
