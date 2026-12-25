package app.hononeko.miru.http

import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.http.auth.publicApi
import app.hononeko.miru.http.auth.requireApiKey
import app.hononeko.miru.http.auth.requireFeatureFlag
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.HistorySortDirection
import app.hononeko.miru.persistence.model.HistorySortField
import app.hononeko.miru.service.TAUTULLI_DEFAULT_QUERY_DAYS
import app.hononeko.miru.service.TautulliCompatService
import app.hononeko.miru.service.TautulliHistoryQuery
import app.hononeko.miru.service.TautulliHomeStatsQuery
import app.hononeko.miru.service.TautulliLibrariesSortField
import app.hononeko.miru.service.TautulliLibrariesTableQuery
import app.hononeko.miru.service.TautulliStat
import arrow.core.Either
import arrow.core.raise.Raise
import arrow.core.raise.either
import arrow.core.raise.ensure
import arrow.core.raise.ensureNotNull
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.encodeURLParameter
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respondOutputStream
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
import java.time.LocalDate
import java.time.format.DateTimeParseException
import app.hononeko.miru.domain.error.toProblemDetails

private val tautulliLogger = LoggerFactory.getLogger("app.hononeko.miru.http.TautulliCompatRoutes")

private const val MAX_DAYS = 36_500
private const val MAX_QUERY_DAYS_COUNT = 50
private const val MAX_HIERARCHY_KEYS_COUNT = 50
private const val MAX_ID_LIST_COUNT = 100
private const val MAX_STATS_COUNT = 10_000
private const val MAX_HISTORY_LENGTH = 1_000
private const val DEFAULT_HISTORY_LENGTH = 25

private val COMMANDS =
    listOf(
        "arnold",
        "get_activity",
        "get_children_metadata",
        "get_history",
        "get_home_stats",
        "get_item_user_stats",
        "get_item_watch_time_stats",
        "get_libraries",
        "get_libraries_table",
        "get_library_names",
        "get_metadata",
        "get_server_info",
        "get_tautulli_info",
        "get_user_watch_time_stats",
        "get_users",
        "status",
    )

/** Media types that Tautulli expands to their items by asking Plex, which Miru cannot do. */
private val ITEM_CONTAINER_TYPES = setOf("collection", "playlist")

private val WRITE_EMPTY_DATA: StreamingJsonWriter.() -> Unit = { obj { } }

/** Parameters that Tautulli knows and that would narrow or change the answer: ignoring them would answer something else. */
private val UNSUPPORTED_PARAMETERS =
    mapOf(
        "get_home_stats" to listOf("before", "after"),
        "get_history" to
            listOf(
                "user",
                "start_date",
                "transcode_decision",
                "guid",
                "reference_id",
                "search",
                "json_data",
            ),
        "get_libraries_table" to listOf("json_data"),
        "status" to listOf("check"),
    )

private val LIBRARIES_TABLE_SORT_FIELDS =
    mapOf(
        "section_name" to TautulliLibrariesSortField.SECTION_NAME,
        "section_type" to TautulliLibrariesSortField.SECTION_TYPE,
        "count" to TautulliLibrariesSortField.COUNT,
        "parent_count" to TautulliLibrariesSortField.PARENT_COUNT,
        "child_count" to TautulliLibrariesSortField.CHILD_COUNT,
        "last_accessed" to TautulliLibrariesSortField.LAST_ACCESSED,
        "last_played" to TautulliLibrariesSortField.LAST_PLAYED,
        "plays" to TautulliLibrariesSortField.PLAYS,
        "duration" to TautulliLibrariesSortField.DURATION,
    )

private val HISTORY_SORT_FIELDS =
    mapOf(
        "date" to HistorySortField.STARTED_AT,
        "started" to HistorySortField.STARTED_AT,
        "stopped" to HistorySortField.STOPPED_AT,
        "duration" to HistorySortField.WATCHED_DURATION,
        "full_title" to HistorySortField.TITLE,
    )

private data class TautulliAnswer(
    val writeData: StreamingJsonWriter.() -> Unit,
    val message: String? = null,
)

/**
 * The part of Tautulli's API v2 that Kometa, Seerr, Maintainerr, Homepage, Homarr, and Home Assistant use,
 * mounted per Plex server under `/tautulli/{serverRef}/api/v2` (with Seerr deep-links under
 * `/tautulli/{serverRef}/info`). Errors on `/api/v2` have Tautulli's format rather than Problem Details,
 * and the API key may be in the query, so nothing here may log the request URI.
 */
fun Route.tautulliCompatRoutes(
    tautulliCompatService: TautulliCompatService,
    watchedThresholdPercent: Int,
    appVersion: String,
) {
    requireApiKey(
        role = MiruRole.ADMIN,
        queryParam = "apikey",
        invalidKeyMessage = "Invalid apikey",
        forbiddenMessage = "The apikey must belong to an administrator",
        onError = { call, error -> call.respondTautulliError(error) },
    ) {
        requireFeatureFlag(MiruFeature.TAUTULLI_COMPAT) {
            get("/tautulli/{serverRef}/api/v2") {
                val serverRef = call.parameters["serverRef"].orEmpty()
                val params = call.request.queryParameters
                val outcome: Either<MiruError, TautulliAnswer> =
                    try {
                        either<MiruError, TautulliAnswer> {
                            tautulliCompatService.resolvePlexServer(serverRef).map {}.bind()
                            val command = requireCommand(params)
                            rejectUnsupported(command, params)
                            when (command) {
                                "get_tautulli_info" -> TautulliAnswer({ writeTautulliInfo(appVersion) })
                                "get_server_info" -> {
                                    val info = tautulliCompatService.serverInfo(serverRef).bind()
                                    TautulliAnswer({ writeTautulliServerInfo(info) })
                                }
                                "get_activity" -> activity(serverRef, params, tautulliCompatService)
                                "get_libraries" -> {
                                    val libs = tautulliCompatService.libraries(serverRef).bind()
                                    TautulliAnswer({ writeTautulliLibraries(libs) })
                                }
                                "get_library_names" -> {
                                    val libs = tautulliCompatService.libraries(serverRef).bind()
                                    TautulliAnswer({ writeTautulliLibraryNames(libs) })
                                }
                                "get_libraries_table" -> librariesTable(serverRef, params, tautulliCompatService)
                                "get_metadata" -> {
                                    val meta = tautulliCompatService.metadata(serverRef, requiredId(params, "rating_key")).bind()
                                    TautulliAnswer({ writeTautulliMetadata(meta) })
                                }
                                "get_children_metadata" -> {
                                    val children = tautulliCompatService.children(serverRef, requiredId(params, "rating_key")).bind()
                                    TautulliAnswer({ writeTautulliChildren(children) })
                                }
                                "get_users" -> {
                                    val users = tautulliCompatService.users(serverRef).bind()
                                    TautulliAnswer({ writeTautulliUsers(users) })
                                }
                                "get_home_stats" -> homeStats(serverRef, params, tautulliCompatService)
                                "get_history" -> history(serverRef, params, tautulliCompatService, watchedThresholdPercent)
                                "get_item_watch_time_stats" -> itemWatchTimeStats(serverRef, params, tautulliCompatService)
                                "get_item_user_stats" -> itemUserStats(serverRef, params, tautulliCompatService)
                                "get_user_watch_time_stats" -> userWatchTimeStats(serverRef, params, tautulliCompatService)
                                "status" -> TautulliAnswer(WRITE_EMPTY_DATA, message = "Ok")
                                else -> TautulliAnswer({ value("Get to the chopper!") })
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Either.Left(MiruError.InternalError(message = e.message ?: "Unhandled server exception", cause = e))
                    }

                outcome.fold(
                    ifLeft = { error -> call.respondTautulliError(error) },
                    ifRight = { answer -> call.respondTautulli(HttpStatusCode.OK, "success", answer.message, answer.writeData) },
                )
            }
        }
    }

    publicApi {
        requireFeatureFlag(MiruFeature.TAUTULLI_COMPAT) {
            get("/tautulli/{serverRef}/info") {
                val serverRef = call.parameters["serverRef"].orEmpty()
                tautulliCompatService.resolvePlexServer(serverRef).fold(
                    ifLeft = { error -> call.respondError(error) },
                    ifRight = { server ->
                        val rawRatingKey = call.request.queryParameters["rating_key"]?.trim().orEmpty()
                        val encodedServerId = server.id.encodeURLParameter()
                        val target =
                            when {
                                rawRatingKey.isNotEmpty() && INFO_RATING_KEY_REGEX.matches(rawRatingKey) ->
                                    "/history?media=$rawRatingKey&serverId=$encodedServerId"
                                rawRatingKey.isNotEmpty() ->
                                    "/info?rating_key=${rawRatingKey.encodeURLParameter()}&serverId=$encodedServerId"
                                else ->
                                    "/info?serverId=$encodedServerId"
                            }
                        call.response.header(HttpHeaders.CacheControl, "no-store")
                        call.respondRedirect(target, permanent = false)
                    },
                )
            }
        }
    }
}

private fun Raise<MiruError>.requireCommand(params: Parameters): String {
    val possible = "Possible commands are: ${COMMANDS.joinToString(", ")}"
    val command = ensureNotNull(params.text("cmd")) { MiruError.ValidationError("Parameter cmd is required. $possible") }
    ensure(command in COMMANDS) { MiruError.ValidationError("Unknown command. $possible") }
    val outType = params.text("out_type")
    ensure(outType == null || outType == "json") { unsupported("out_type") }
    ensure(params.text("callback") == null) { unsupported("callback") }
    return command
}

private fun Raise<MiruError>.rejectUnsupported(
    command: String,
    params: Parameters,
) {
    UNSUPPORTED_PARAMETERS[command].orEmpty().forEach { name ->
        ensure(params.text(name) == null) { unsupported(name) }
    }
}

private suspend fun Raise<MiruError>.activity(
    serverRef: String,
    params: Parameters,
    service: TautulliCompatService,
): TautulliAnswer {
    val result =
        service
            .activity(
                serverRef = serverRef,
                sessionKey = params.text("session_key"),
                sessionId = params.text("session_id"),
            ).bind()
    return TautulliAnswer({ writeTautulliActivity(result) })
}

private suspend fun Raise<MiruError>.librariesTable(
    serverRef: String,
    params: Parameters,
    service: TautulliCompatService,
): TautulliAnswer {
    val sortBy =
        ensureNotNull(LIBRARIES_TABLE_SORT_FIELDS[params.text("order_column") ?: "section_name"]) {
            MiruError.ValidationError("order_column must be one of ${LIBRARIES_TABLE_SORT_FIELDS.keys.joinToString(", ")}")
        }
    val sortDir =
        when ((params.text("order_dir") ?: "asc").lowercase()) {
            "asc" -> HistorySortDirection.ASC
            "desc" -> HistorySortDirection.DESC
            else -> raise(MiruError.ValidationError("order_dir must be asc or desc"))
        }
    val query =
        TautulliLibrariesTableQuery(
            sortBy = sortBy,
            sortDir = sortDir,
            search = params.text("search"),
            start = int(params, "start", default = 0, range = 0..Int.MAX_VALUE),
            length = int(params, "length", default = DEFAULT_HISTORY_LENGTH, range = 1..MAX_HISTORY_LENGTH),
        )
    val draw = int(params, "draw", default = 1, range = 0..Int.MAX_VALUE)
    val table = service.librariesTable(serverRef, query).bind()
    return TautulliAnswer({ writeTautulliLibrariesTable(table, draw) })
}

private suspend fun Raise<MiruError>.homeStats(
    serverRef: String,
    params: Parameters,
    service: TautulliCompatService,
): TautulliAnswer {
    val statId = params.text("stat_id")
    val stats =
        if (statId == null) {
            TautulliStat.entries
        } else {
            val stat =
                ensureNotNull(TautulliStat.entries.firstOrNull { it.id == statId }) {
                    MiruError.ValidationError("stat_id must be one of ${TautulliStat.entries.joinToString(", ") { it.id }}")
                }
            listOf(stat)
        }
    val byDuration =
        when (params.text("stats_type") ?: "plays") {
            "plays", "0" -> false
            "duration", "1" -> true
            else -> raise(MiruError.ValidationError("stats_type must be plays or duration"))
        }
    val query =
        TautulliHomeStatsQuery(
            stats = stats,
            timeRangeDays = int(params, "time_range", default = 30, range = 0..MAX_DAYS),
            start = int(params, "stats_start", default = 0, range = 0..MAX_STATS_COUNT),
            count = int(params, "stats_count", default = 10, range = 0..MAX_STATS_COUNT),
            byDuration = byDuration,
            sectionId = params.text("section_id"),
            userIds = boundedList(params, "user_id"),
        )
    val homeStatsResult = service.homeStats(serverRef, query).bind()
    return TautulliAnswer({ writeTautulliHomeStats(homeStatsResult, byDuration) })
}

private suspend fun Raise<MiruError>.history(
    serverRef: String,
    params: Parameters,
    service: TautulliCompatService,
    watchedThresholdPercent: Int,
): TautulliAnswer {
    ensure((params.text("include_activity") ?: "0") in setOf("0", "false")) { unsupported("include_activity") }
    val sortBy =
        ensureNotNull(HISTORY_SORT_FIELDS[params.text("order_column") ?: "date"]) {
            MiruError.ValidationError("order_column must be one of ${HISTORY_SORT_FIELDS.keys.joinToString(", ")}")
        }
    val sortDir =
        when ((params.text("order_dir") ?: "desc").lowercase()) {
            "asc" -> HistorySortDirection.ASC
            "desc" -> HistorySortDirection.DESC
            else -> raise(MiruError.ValidationError("order_dir must be asc or desc"))
        }
    val mediaTypes = boundedList(params, "media_type")?.takeUnless { "all" in it }
    ensure(mediaTypes == null || mediaTypes.none { it == "collection" || it == "playlist" }) { unsupported("media_type") }
    val query =
        TautulliHistoryQuery(
            userIds = boundedList(params, "user_id"),
            ratingKeys = boundedList(params, "rating_key"),
            parentRatingKeys = hierarchyKeys(params, "parent_rating_key"),
            grandparentRatingKeys = hierarchyKeys(params, "grandparent_rating_key"),
            sectionIds = boundedList(params, "section_id"),
            mediaTypes = mediaTypes?.mapTo(LinkedHashSet()) { if (it == "live") "live_tv" else it },
            after = date(params, "after"),
            before = date(params, "before"),
            sortBy = sortBy,
            sortDir = sortDir,
            start = int(params, "start", default = 0, range = 0..Int.MAX_VALUE),
            length = int(params, "length", default = DEFAULT_HISTORY_LENGTH, range = 1..MAX_HISTORY_LENGTH),
        )
    val draw = int(params, "draw", default = 1, range = 0..Int.MAX_VALUE)
    val historyResult = service.history(serverRef, query).bind()
    return TautulliAnswer({ writeTautulliHistory(historyResult, draw, watchedThresholdPercent) })
}

private suspend fun Raise<MiruError>.itemWatchTimeStats(
    serverRef: String,
    params: Parameters,
    service: TautulliCompatService,
): TautulliAnswer {
    val ratingKey = itemRatingKey(params)
    val queryDays = queryDays(params)
    val windows = service.itemWatchTimeStats(serverRef, ratingKey, queryDays).bind()
    return TautulliAnswer({ writeWatchTimeStats(windows) })
}

private suspend fun Raise<MiruError>.itemUserStats(
    serverRef: String,
    params: Parameters,
    service: TautulliCompatService,
): TautulliAnswer {
    val stats = service.itemUserStats(serverRef, itemRatingKey(params)).bind()
    return TautulliAnswer({ writeItemUserStats(stats) })
}

private suspend fun Raise<MiruError>.userWatchTimeStats(
    serverRef: String,
    params: Parameters,
    service: TautulliCompatService,
): TautulliAnswer {
    val userId = requiredId(params, "user_id")
    val queryDays = queryDays(params)
    val windows = service.userWatchTimeStats(serverRef, userId, queryDays).bind()
    return TautulliAnswer({ writeWatchTimeStats(windows) })
}

/** The rating key of the item that a command is about. Collections and playlists would need Plex to list their items. */
private fun Raise<MiruError>.itemRatingKey(params: Parameters): String {
    ensure(params.text("media_type")?.lowercase() !in ITEM_CONTAINER_TYPES) { unsupported("media_type") }
    return requiredId(params, "rating_key")
}

/** A required ID, which in Tautulli is always a number. */
private fun Raise<MiruError>.requiredId(
    params: Parameters,
    name: String,
): String {
    val raw = ensureNotNull(params.text(name)) { MiruError.ValidationError("Parameter $name is required") }
    ensure(raw.all { it in '0'..'9' }) { MiruError.ValidationError("$name must be a number") }
    return raw
}

/** Days of the watch time windows, like "1,7,30,0", where 0 is all time. */
private fun Raise<MiruError>.queryDays(params: Parameters): List<Int> {
    val raw = params.values("query_days") ?: return TAUTULLI_DEFAULT_QUERY_DAYS
    ensure(raw.size <= MAX_QUERY_DAYS_COUNT) {
        MiruError.ValidationError("query_days may contain at most $MAX_QUERY_DAYS_COUNT values")
    }
    return raw.map { value ->
        val days = value.toIntOrNull()
        ensure(days != null && days in 0..MAX_DAYS) {
            MiruError.ValidationError("query_days must be numbers from 0 to $MAX_DAYS separated by commas")
        }
        days
    }
}

private fun Raise<MiruError>.boundedList(
    params: Parameters,
    name: String,
    max: Int = MAX_ID_LIST_COUNT,
): Set<String>? {
    val raw = params.values(name) ?: return null
    ensure(raw.size <= max) {
        MiruError.ValidationError("$name may contain at most $max values")
    }
    return raw.toSet()
}

private fun Raise<MiruError>.hierarchyKeys(
    params: Parameters,
    name: String,
): Set<String>? {
    val raw = params.values(name) ?: return null
    ensure(raw.size <= MAX_HIERARCHY_KEYS_COUNT) {
        MiruError.ValidationError("$name may contain at most $MAX_HIERARCHY_KEYS_COUNT distinct rating keys")
    }
    return raw.toSet().also { keys ->
        ensure(keys.all { key -> key.all { it in '0'..'9' } }) {
            MiruError.ValidationError("$name must contain numeric rating keys")
        }
    }
}

private fun Parameters.text(name: String): String? = this[name]?.trim()?.takeIf { it.isNotEmpty() }

/** The comma-separated values of [name] in their order, or null without any. */
private fun Parameters.values(name: String): List<String>? =
    text(name)
        ?.split(',')
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() }
        ?.takeIf { it.isNotEmpty() }

private fun Raise<MiruError>.int(
    params: Parameters,
    name: String,
    default: Int,
    range: IntRange,
): Int {
    val raw = params.text(name) ?: return default
    val value = raw.toIntOrNull()
    ensure(value != null && value in range) {
        val limits = if (range.last == Int.MAX_VALUE) "at least ${range.first}" else "from ${range.first} to ${range.last}"
        MiruError.ValidationError("$name must be a number $limits")
    }
    return value
}

private fun Raise<MiruError>.date(
    params: Parameters,
    name: String,
): LocalDate? {
    val raw = params.text(name) ?: return null
    // ISO dates also have signed years of up to 9 digits, whose start of day overflows epoch milliseconds
    ensure(TAUTULLI_DATE_REGEX.matches(raw)) { invalidDate(name) }
    return try {
        LocalDate.parse(raw)
    } catch (_: DateTimeParseException) {
        raise(invalidDate(name))
    }
}

private val TAUTULLI_DATE_REGEX = Regex("""\d{4}-\d{2}-\d{2}""")
private val INFO_RATING_KEY_REGEX = Regex("^[A-Za-z0-9_-]+$")

private fun invalidDate(name: String): MiruError = MiruError.ValidationError("$name must be a date like 2026-01-31")

private fun unsupported(parameter: String): MiruError =
    MiruError.ValidationError("Parameter $parameter is not supported by Miru, or not with this value")

private suspend fun ApplicationCall.respondTautulliError(error: MiruError) {
    val message =
        when (error) {
            is MiruError.ValidationError, is MiruError.Unauthorized, is MiruError.Forbidden, is MiruError.NotFound -> error.message
            else -> {
                tautulliLogger.error("Tautulli API request failed: {}", error.message, (error as? MiruError.InternalError)?.cause)
                error.toProblemDetails().detail
            }
        }
    respondTautulli(error.toHttpStatus(), "error", message, WRITE_EMPTY_DATA)
}

private suspend fun ApplicationCall.respondTautulli(
    status: HttpStatusCode,
    result: String,
    message: String?,
    writeData: StreamingJsonWriter.() -> Unit,
) {
    response.header(HttpHeaders.CacheControl, "no-store")
    respondOutputStream(ContentType.Application.Json, status) {
        StreamingJsonWriter.writeTo(this) {
            writeTautulliEnvelope(result, message, writeData)
        }
    }
}
