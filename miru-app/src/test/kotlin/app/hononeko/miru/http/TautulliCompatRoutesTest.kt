package app.hononeko.miru.http

import app.hononeko.miru.MiruJson
import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.adapter.plex.PlexMediaServerAdapter
import app.hononeko.miru.adapter.plex.createPlexHttpClient
import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.http.auth.SESSION_COOKIE_NAME
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.adapter.plex.PlexConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.config.TautulliCompatConfig
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.service.TautulliCompatService
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.http.isSuccess
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.HttpServerOptions
import app.hononeko.miru.runtime.StreamingRouteDeps

private const val DAY_MS = 86_400_000L
private const val NOW_MS = 1_795_000_000_000L
private const val SERVER_ID = "srv-1"
private const val SERVER_SLUG = "plex-main"
private const val OTHER_SERVER_ID = "srv-2"
private const val OTHER_SERVER_SLUG = "plex-backup"
private const val JELLYFIN_SERVER_ID = "srv-jf"
private const val JELLYFIN_SERVER_SLUG = "jellyfin-main"

private class TautulliHarness(
    private val tempDir: Path,
    private val dbHandle: DatabaseHandle,
    val authService: AuthService,
    val adminKey: String,
    val userKey: String,
    val adminSession: String,
) : AutoCloseable {
    val servers = ExposedMediaServerRepository(dbHandle)
    val history = ExposedPlaybackHistoryRepository(dbHandle)
    val library = ExposedLibraryRepository(dbHandle)
    val users = ExposedUserRepository(dbHandle)
    val accounts = ExposedAuthAccountRepository(dbHandle)
    var plexAdapter: MediaServerAdapter? = null
    val adaptersByServerId = LinkedHashMap<String, MediaServerAdapter>()
    private val ids = AtomicInteger()

    val service =
        TautulliCompatService(
            playbackHistoryRepository = history,
            userRepository = users,
            libraryRepository = library,
            mediaServerRepository = servers,
            adapterResolver =
                ServerAdapterResolver.of(
                    adapterForServer = { id -> adaptersByServerId[id] ?: if (id == SERVER_ID) plexAdapter else null },
                ),
            clock = { NOW_MS },
            authAccountRepository = accounts,
            featurePolicy = MediaFeaturePolicy.ALL_ENABLED,
        )

    suspend fun play(
        ratingKey: String,
        title: String,
        mediaType: String = "movie",
        grandparentTitle: String? = null,
        year: Int? = null,
        sectionKey: String? = "1",
        userId: String = "u-1",
        daysAgo: Int = 1,
        watchedSec: Int = 600,
        completionPercent: Double = 100.0,
        isWatched: Boolean = true,
        serverId: String = SERVER_ID,
    ) {
        val id = ids.incrementAndGet()
        val stoppedAtMs = NOW_MS - daysAgo * DAY_MS + id
        history
            .insert(
                PlaybackHistoryRecord(
                    id = "play-$id",
                    serverId = serverId,
                    userId = userId,
                    media =
                        MediaMetadataRecord(
                            ratingKey = ratingKey,
                            mediaType = mediaType,
                            title = title,
                            parentTitle = grandparentTitle?.let { "Season 1" },
                            grandparentTitle = grandparentTitle,
                            parentIndex = grandparentTitle?.let { 1 },
                            mediaIndex = grandparentTitle?.let { 2 },
                            year = year,
                            thumbPath = "/library/metadata/$ratingKey/thumb/1",
                            librarySectionKey = sectionKey,
                            durationMs = 1_200_000L,
                        ),
                    viewOffsetMs = 1_200_000L,
                    watchedDurationSec = watchedSec,
                    pausedDurationSec = 30,
                    completionPercent = completionPercent,
                    isWatched = isWatched,
                    streamTech = StreamTechRecord(streamDecision = "direct_stream"),
                    player =
                        PlayerRecord(
                            playerName = "TV",
                            playerPlatform = "tvOS",
                            playerProduct = "Plex for Apple TV",
                            playerMachineId = "machine-1",
                            ipAddress = "192.0.2.7",
                            location = "lan",
                        ),
                    startedAtMs = stoppedAtMs - watchedSec * 1_000L,
                    stoppedAtMs = stoppedAtMs,
                ),
            ).shouldBeRight()
    }

    suspend fun cacheItem(
        ratingKey: String,
        mediaType: String,
        sectionKey: String,
        grandparentTitle: String,
        grandparentRatingKey: String?,
    ) {
        library
            .upsertMediaItems(
                listOf(
                    MediaItemCacheRecord(
                        serverId = SERVER_ID,
                        ratingKey = ratingKey,
                        sectionKey = sectionKey,
                        mediaType = mediaType,
                        title = "Item $ratingKey",
                        grandparentTitle = grandparentTitle,
                        addedAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                        grandparentRatingKey = grandparentRatingKey,
                    ),
                ),
            ).shouldBeRight()
    }

    override fun close() {
        dbHandle.close()
        tempDir.toFile().deleteRecursively()
    }
}

private suspend fun createTautulliHarness(): TautulliHarness {
    val dir = Files.createTempDirectory("miru-tautulli-test-")
    val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
    val servers = ExposedMediaServerRepository(handle)
    val users = ExposedUserRepository(handle)
    for ((serverId, slug) in listOf(SERVER_ID to SERVER_SLUG, OTHER_SERVER_ID to OTHER_SERVER_SLUG)) {
        servers
            .upsert(
                MediaServerRecord(
                    id = serverId,
                    slug = slug,
                    name = serverId,
                    serverType = "plex",
                    machineId = "machine-$serverId",
                    baseUrl = "http://$serverId:32400",
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                ),
            ).shouldBeRight()
    }
    servers
        .upsert(
            MediaServerRecord(
                id = JELLYFIN_SERVER_ID,
                slug = JELLYFIN_SERVER_SLUG,
                name = "Jellyfin Main",
                serverType = "jellyfin",
                machineId = "machine-jf",
                baseUrl = "http://jellyfin:8096",
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        ).shouldBeRight()
    suspend fun user(
        id: String,
        externalId: String,
        username: String,
        serverId: String = SERVER_ID,
    ) = users
        .upsert(
            UserRecord(
                id = id,
                serverId = serverId,
                externalUserId = externalId,
                username = username,
                displayName = username.replaceFirstChar { it.uppercase() },
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        ).shouldBeRight()
    user("u-1", "1001", "alice")
    user("u-2", "1002", "bob")
    user("u-3", "1003", "carol")
    user("u-other", "1001", "alice", serverId = OTHER_SERVER_ID)

    val authService =
        AuthService(
            accountRepository = ExposedAuthAccountRepository(handle),
            sessionRepository = ExposedAuthSessionRepository(handle),
            apiKeyRepository = ExposedApiKeyRepository(handle),
            userRepository = users,
            passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
            authConfig = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = "super-secret-session-signing-key-32-chars"),
        )
    val login = authService.setupInitialAdmin("admin", "Admin-password-123").shouldBeRight()
    val admin = login.principal
    val adminKey = authService.createApiKey(admin.accountId, "kometa", MiruRole.ADMIN).shouldBeRight().rawKey
    val userKey = authService.createApiKey(admin.accountId, "viewer", MiruRole.USER).shouldBeRight().rawKey
    return TautulliHarness(dir, handle, authService, adminKey, userKey, login.signedToken)
}

private fun ApplicationTestBuilder.setupTautulliApp(
    harness: TautulliHarness,
    enabled: Boolean = true,
    authMode: AuthMode = AuthMode.LOCAL,
) {
    application {
        miruModule(
            config =
                AppConfig(
                    server = ServerConfig(host = "127.0.0.1", port = 8080),
                    database = DatabaseConfig.Sqlite(":memory:"),
                    session = SessionConfig(watchedThresholdPercent = 80),
                    auth = AuthConfig(mode = authMode, sessionSecret = "super-secret-session-signing-key-32-chars"),
                    tautulliCompat = TautulliCompatConfig(enabled = enabled),
                ),
            serverOptions = HttpServerOptions(appVersion = "9.8.7"),
            auth = AuthRouteDeps(authService = harness.authService),
            streaming = StreamingRouteDeps(tautulliCompatService = harness.service),
        )
    }
}

private suspend fun HttpClient.tautulli(
    vararg params: Pair<String, Any>,
    serverRef: String = SERVER_SLUG,
): HttpResponse =
    get("/tautulli/$serverRef/api/v2") {
        params.forEach { (name, value) -> parameter(name, value) }
    }

private suspend fun HttpResponse.envelope(): JsonObject =
    MiruJson.parseToJsonElement(bodyAsText()).jsonObject.getValue("response").jsonObject

private val JsonObject.result get() = getValue("result").jsonPrimitive.content
private val JsonObject.message get() = getValue("message").jsonPrimitive.content
private val JsonObject.data: JsonElement get() = getValue("data")

private class KometaFailed(
    message: String,
) : Exception(message)

/**
 * What `modules/tautulli.py` of Kometa 2.5.5 does with the answers, down to the types it relies on: a section ID only
 * equals another number, a missing key is an error, and an item has to be of the library's kind.
 */
private class KometaTautulli private constructor(
    private val client: HttpClient,
    private val apiKey: String,
    private val sectionKey: Int,
    private val libraryKind: String,
    private val plexItems: Map<Int, String>,
    private val hasSection: Boolean,
) {
    suspend fun ratingKeys(
        listType: String,
        days: Int = 30,
        size: Int = 10,
        minimum: Int = 0,
        allItems: Boolean = false,
    ): List<Int> {
        val params = mutableListOf<Pair<String, Any>>("time_range" to days, "stats_count" to size)
        if (hasSection && !allItems) params += "section_id" to sectionKey
        val statId = "${listType}_${if (libraryKind == "show") "tv" else "movies"}"
        val items = homeStatRows(statId, params)
        val countField = if (listType == "popular") "users_watched" else "total_plays"
        val keys = mutableListOf<Int>()
        for (item in items) {
            val inSection = allItems || item.getValue("section_id") == JsonPrimitive(sectionKey)
            if (!inSection || keys.size >= size) continue
            if (item.getValue(countField).jsonPrimitive.int < minimum) continue
            val ratingKey = item.getValue("rating_key").jsonPrimitive.int
            if (plexItems[ratingKey] == libraryKind) keys += ratingKey
        }
        return keys
    }

    suspend fun artistKeys(listType: String): List<Int> {
        val items = homeStatRows("${listType}_music", listOf("time_range" to 30, "stats_count" to 100, "section_id" to sectionKey))
        val countField = if (listType == "popular") "users_watched" else "total_plays"
        val counts = LinkedHashMap<Int, Int>()
        for (item in items) {
            if (item.getValue("media_type").jsonPrimitive.content != "track") continue
            if (item.getValue("section_id").jsonPrimitive.int != sectionKey) continue
            val key = item.getValue("grandparent_rating_key").jsonPrimitive.int
            counts[key] = (counts[key] ?: 0) + item.getValue(countField).jsonPrimitive.int
        }
        return counts.entries.sortedByDescending { it.value }.map { it.key }.filter { plexItems[it] == "artist" }
    }

    /** Playlists and collections of tracks, which read the history page by page. */
    suspend fun trackCounts(after: String): Map<Int, Int> {
        val counts = LinkedHashMap<Int, Int>()
        var start = 0
        while (true) {
            val history =
                request(
                    "get_history",
                    "after" to after,
                    "media_type" to "track",
                    "grouping" to 0,
                    "order_column" to "date",
                    "order_dir" to "desc",
                    "start" to start,
                    "length" to 1000,
                    "section_id" to sectionKey,
                ).data.jsonObject
            val rows = history.getValue("data").jsonArray.map { it.jsonObject }
            for (row in rows) {
                val key = row.getValue("rating_key").jsonPrimitive.int
                counts[key] = (counts[key] ?: 0) + (row["group_count"]?.jsonPrimitive?.intOrNull ?: 1)
            }
            start += rows.size
            if (rows.isEmpty() || start >= history.getValue("recordsFiltered").jsonPrimitive.int) return counts
        }
    }

    private suspend fun homeStatRows(
        statId: String,
        params: List<Pair<String, Any>>,
    ): List<JsonObject> {
        val stats = request("get_home_stats", *params.toTypedArray()).data as JsonArray
        val rows =
            stats
                .map { it.jsonObject }
                .firstOrNull { it.getValue("stat_id").jsonPrimitive.content == statId }
                ?.getValue("rows")
                ?.jsonArray
                .orEmpty()
        if (rows.isEmpty()) throw KometaFailed("Tautulli Error: No items found")
        return rows.map { it.jsonObject }
    }

    private suspend fun request(
        command: String,
        vararg params: Pair<String, Any>,
    ): JsonObject = client.tautulli("apikey" to apiKey, "cmd" to command, *params).envelope()

    companion object {
        suspend fun connect(
            client: HttpClient,
            apiKey: String,
            sectionKey: Int,
            libraryKind: String,
            plexItems: Map<Int, String>,
        ): KometaTautulli {
            val info = client.tautulli("apikey" to apiKey, "cmd" to "get_tautulli_info").envelope()
            if (info.result != "success") throw KometaFailed("Tautulli Error: ${info.message}")
            val version = info.data.jsonObject.getValue("tautulli_version").jsonPrimitive.content
            val hasSection = version.split(".")[1].toInt() > 11
            return KometaTautulli(client, apiKey, sectionKey, libraryKind, plexItems, hasSection)
        }
    }
}

/** A movie or TV show in Seerr's own database, by its Plex rating key. */
private data class SeerrMedia(
    val ratingKey: String,
    val type: String,
)

private data class SeerrMediaWatchData(
    val plexIds: List<Long>,
    val playCount: Int,
    val playCount7Days: Int,
    val playCount30Days: Int,
)

private data class SeerrUserWatchData(
    val playCount: Int?,
    val recentlyWatched: List<SeerrMedia>,
    val watchHistory: List<JsonObject>,
)

/**
 * What Seerr (develop at f9be068) does with Tautulli's answers: `server/api/tautulli.ts`, the settings test of
 * `routes/settings`, and the watch data of `routes/media.ts` and `routes/user/index.ts`. It is JavaScript, so IDs are
 * compared with `===` and must be numbers, and an empty key is false.
 */
private class SeerrTautulli(
    private val client: HttpClient,
    private val apiKey: String,
) {
    var historyRequests = 0
        private set

    /** Seerr saves its Tautulli settings only when Tautulli answers and is 2.9.0 or later. */
    suspend fun testConnection(): Boolean {
        val response = client.tautulli("apikey" to apiKey, "cmd" to "get_tautulli_info")
        if (!response.status.isSuccess()) return false
        val version = response.envelope().data.jsonObject["tautulli_version"]?.jsonPrimitive?.content ?: return false
        // semver.coerce
        val parts = Regex("""(\d+)(?:\.(\d+))?(?:\.(\d+))?""").find(version)?.groupValues?.drop(1) ?: return false
        val (major, minor, patch) = parts.map { it.ifEmpty { "0" }.toInt() }
        return compareValuesBy(Triple(major, minor, patch), Triple(2, 9, 0), { it.first }, { it.second }, { it.third }) >= 0
    }

    suspend fun mediaWatchData(ratingKey: String): SeerrMediaWatchData {
        val stats = data("get_item_watch_time_stats", "rating_key" to ratingKey, "grouping" to 1).jsonArray.map { it.jsonObject }
        val users = data("get_item_user_stats", "rating_key" to ratingKey, "grouping" to 1).jsonArray.map { it.jsonObject }

        fun plays(days: Long) = stats.firstOrNull { it.number("query_days") == days }?.number("total_plays")?.toInt() ?: 0
        return SeerrMediaWatchData(users.mapNotNull { it.number("user_id") }, plays(0), plays(7), plays(30))
    }

    suspend fun userWatchData(
        plexId: Long,
        library: List<SeerrMedia>,
    ): SeerrUserWatchData {
        val stats = data("get_user_watch_time_stats", "user_id" to plexId, "query_days" to 0, "grouping" to 1).jsonArray
        val playCount = stats.firstOrNull()?.jsonObject?.number("total_plays")?.toInt()
        val history = watchHistory(plexId)

        fun watchedKey(record: JsonObject): JsonElement? =
            if (record.text("media_type") == "movie") record["rating_key"] else record["grandparent_rating_key"]

        // The database query compares loosely, the order uses parseInt(media.ratingKey) === key
        val watched =
            library.filter { media ->
                history.any { record ->
                    (record.text("media_type") == if (media.type == "movie") "movie" else "episode") &&
                        watchedKey(record)?.jsonPrimitive?.content == media.ratingKey
                }
            }
        val recentlyWatched =
            watched.sortedBy { media ->
                history.indexOfFirst { record ->
                    val key = watchedKey(record)
                    key is JsonPrimitive && !key.isString && key.longOrNull == media.ratingKey.toLong()
                }
            }
        return SeerrUserWatchData(playCount, recentlyWatched, history)
    }

    /** Pages of 100 until there are 20 different movies and shows, or no more plays. */
    private suspend fun watchHistory(plexId: Long): List<JsonObject> {
        var results = emptyList<JsonObject>()
        var start = 0
        while (results.size < 20) {
            historyRequests++
            val page =
                data(
                    "get_history",
                    "grouping" to 1,
                    "order_column" to "date",
                    "order_dir" to "desc",
                    "user_id" to plexId,
                    "media_type" to "movie,episode",
                    "length" to 100,
                    "start" to start,
                ).jsonObject
                    .getValue("data")
                    .jsonArray
                    .map { it.jsonObject }
            if (page.isEmpty()) return results
            results = uniqWith(results + page)
            start += 100
        }
        return results.take(20)
    }

    /** lodash's uniqWith with Seerr's comparator: the same show, else the same season, else the same item. */
    private fun uniqWith(records: List<JsonObject>): List<JsonObject> {
        fun same(
            a: JsonObject,
            b: JsonObject,
        ): Boolean =
            when {
                truthy(a["grandparent_rating_key"]) && truthy(b["grandparent_rating_key"]) ->
                    strictEquals(a["grandparent_rating_key"], b["grandparent_rating_key"])
                truthy(a["parent_rating_key"]) && truthy(b["parent_rating_key"]) ->
                    strictEquals(a["parent_rating_key"], b["parent_rating_key"])
                else -> strictEquals(a["rating_key"], b["rating_key"])
            }
        val kept = mutableListOf<JsonObject>()
        records.forEach { record -> if (kept.none { same(it, record) }) kept += record }
        return kept
    }

    private fun truthy(value: JsonElement?): Boolean =
        value is JsonPrimitive && value !is JsonNull && if (value.isString) value.content.isNotEmpty() else value.content != "0"

    private fun strictEquals(
        a: JsonElement?,
        b: JsonElement?,
    ): Boolean = a is JsonPrimitive && b is JsonPrimitive && a.isString == b.isString && a.content == b.content

    private fun JsonObject.number(name: String): Long? = (this[name] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull

    private fun JsonObject.text(name: String): String? = (this[name] as? JsonPrimitive)?.content

    /** axios throws on an error status, and Seerr then answers 500. */
    private suspend fun data(
        command: String,
        vararg params: Pair<String, Any>,
    ): JsonElement {
        val response = client.tautulli("apikey" to apiKey, "cmd" to command, *params)
        if (!response.status.isSuccess()) throw IllegalStateException("$command failed: ${response.status} ${response.bodyAsText()}")
        return response.envelope().data
    }
}

/**
 * Plays for the watch time commands, on windows of 1, 7 and 30 days and all time. A play [daysAgo] days ago stopped at
 * the start of that window, so it is in it. All plays are 600 seconds unless said otherwise.
 */
private suspend fun seedWatchTime(harness: TautulliHarness) {
    harness.cacheItem("501", "episode", "2", "Severance", "500")
    harness.cacheItem("502", "episode", "2", "Severance", "500")
    // Another show with the same title, in another section
    harness.cacheItem("601", "episode", "3", "Severance", "600")

    harness.play("100", "Arrival", userId = "u-1", daysAgo = 1)
    harness.play("100", "Arrival", userId = "u-2", daysAgo = 7, watchedSec = 300)
    harness.play("100", "Arrival", userId = "u-1", daysAgo = 30, watchedSec = 120)
    harness.play("100", "Arrival", userId = "u-3", daysAgo = 31, watchedSec = 60)
    harness.play("100", "Arrival", userId = "u-other", daysAgo = 1, serverId = OTHER_SERVER_ID)
    // Plays without watched time, like some imported from Tautulli
    harness.play("150", "Heat", userId = "u-1", daysAgo = 1, watchedSec = 0)
    harness.play("150", "Heat", userId = "u-1", daysAgo = 10)

    harness.play("501", "Good News", "episode", grandparentTitle = "Severance", sectionKey = "2", userId = "u-1", daysAgo = 2)
    harness.play("502", "Half Loop", "episode", grandparentTitle = "Severance", sectionKey = "2", userId = "u-2", daysAgo = 10)
    // No longer in the library, but its show has a unique title in the section
    harness.play("503", "In Perpetuity", "episode", grandparentTitle = "Severance", sectionKey = "2", userId = "u-1", daysAgo = 40)
    harness.play("601", "Other Pilot", "episode", grandparentTitle = "Severance", sectionKey = "3", userId = "u-3", daysAgo = 1)
    harness.play("699", "Other Gone", "episode", grandparentTitle = "Severance", sectionKey = "3", userId = "u-3", daysAgo = 1)
}

private fun userStat(
    friendlyName: String,
    userId: Int,
    thumb: String,
    username: String,
    plays: Int,
    seconds: Int,
): JsonObject =
    JsonObject(
        mapOf(
            "friendly_name" to JsonPrimitive(friendlyName),
            "user_id" to JsonPrimitive(userId),
            "user_thumb" to JsonPrimitive(thumb),
            "username" to JsonPrimitive(username),
            "total_plays" to JsonPrimitive(plays),
            "total_time" to JsonPrimitive(seconds),
        ),
    )

/** The windows of a watch time answer, as query days, seconds and plays. */
private suspend fun HttpResponse.windows(): List<Triple<Int, Long, Int>> {
    status shouldBe HttpStatusCode.OK
    return envelope().data.jsonArray.map { window ->
        val row = window.jsonObject
        row.keys shouldBe setOf("query_days", "total_time", "total_plays")
        Triple(
            row.getValue("query_days").jsonPrimitive.int,
            row.getValue("total_time").jsonPrimitive.longOrNull!!,
            row.getValue("total_plays").jsonPrimitive.int,
        )
    }
}

class TautulliCompatRoutesTest :
    FunSpec({
        test("returns 401/403 before RFC 7807 409 Conflict Problem Details unless enabled") {
            createTautulliHarness().use { harness ->
                testApplication {
                    setupTautulliApp(harness, enabled = false)

                    // Auth/RBAC run before the feature flag check on /api/v2
                    client.tautulli("cmd" to "status").status shouldBe HttpStatusCode.Unauthorized
                    client.tautulli("apikey" to harness.userKey, "cmd" to "status").status shouldBe HttpStatusCode.Forbidden

                    // Authorized admin receives consistent RFC 7807 409 Conflict Problem Details
                    val apiDisabled =
                        client
                            .tautulli("apikey" to harness.adminKey, "cmd" to "status")
                            .shouldBeProblem(HttpStatusCode.Conflict)
                    apiDisabled.type shouldBe "https://miru.hononeko.app/errors/conflict"
                    apiDisabled.detail shouldBe "Tautulli compatibility API is disabled"

                    // Public /info redirect also fails closed with RFC 7807 409 Conflict Problem Details
                    val infoDisabled =
                        client
                            .get("/tautulli/$SERVER_SLUG/info")
                            .shouldBeProblem(HttpStatusCode.Conflict)
                    infoDisabled.type shouldBe "https://miru.hononeko.app/errors/conflict"
                    infoDisabled.detail shouldBe "Tautulli compatibility API is disabled"
                }
            }
        }

        test("takes the API key of an administrator from the query or the header, and answers errors in Tautulli's format") {
            createTautulliHarness().use { harness ->
                testApplication {
                    setupTautulliApp(harness)

                    val missing = client.tautulli("cmd" to "status")
                    missing.status shouldBe HttpStatusCode.Unauthorized
                    missing.envelope().result shouldBe "error"
                    missing.envelope().message shouldBe "Parameter apikey is required or X-Api-Key header is required"
                    missing.envelope().data shouldBe JsonObject(emptyMap())

                    val invalid = client.tautulli("apikey" to "nope", "cmd" to "status")
                    invalid.status shouldBe HttpStatusCode.Unauthorized
                    invalid.envelope().message shouldBe "Invalid apikey"

                    val viewer = client.tautulli("apikey" to harness.userKey, "cmd" to "get_history")
                    viewer.status shouldBe HttpStatusCode.Forbidden
                    viewer.envelope().result shouldBe "error"

                    val query = client.tautulli("apikey" to harness.adminKey, "cmd" to "status")
                    query.status shouldBe HttpStatusCode.OK
                    query.headers[HttpHeaders.CacheControl] shouldBe "no-store"
                    query.envelope().result shouldBe "success"
                    query.envelope().message shouldBe "Ok"

                    // Bare legacy /api/v2 was removed in 2.0
                    client
                        .get("/api/v2?cmd=status") { header("X-Api-Key", harness.adminKey) }
                        .status shouldBe HttpStatusCode.NotFound

                    client
                        .get("/tautulli/$SERVER_SLUG/api/v2?cmd=status") { header("X-Api-Key", harness.adminKey) }
                        .status shouldBe HttpStatusCode.OK

                    // A session is for the web app: other sites could make the browser send its cookie
                    client
                        .get("/tautulli/$SERVER_SLUG/api/v2?cmd=status") { cookie(SESSION_COOKIE_NAME, harness.adminSession) }
                        .status shouldBe HttpStatusCode.Unauthorized

                    val noCommand = client.tautulli("apikey" to harness.adminKey)
                    noCommand.status shouldBe HttpStatusCode.BadRequest
                    noCommand.envelope().message shouldContain "get_home_stats"
                    client
                        .tautulli("apikey" to harness.adminKey, "cmd" to "delete_history")
                        .status shouldBe HttpStatusCode.BadRequest
                }
            }
        }

        test("needs no API key without authentication") {
            createTautulliHarness().use { harness ->
                testApplication {
                    setupTautulliApp(harness, authMode = AuthMode.NONE)
                    client.tautulli("cmd" to "arnold").envelope().result shouldBe "success"
                }
            }
        }

        test("Kometa refuses a wrong API key with its message") {
            createTautulliHarness().use { harness ->
                testApplication {
                    setupTautulliApp(harness)
                    val failure = runCatching { KometaTautulli.connect(client, "nope", 1, "movie", emptyMap()) }.exceptionOrNull()
                    failure?.message shouldBe "Tautulli Error: Invalid apikey"
                }
            }
        }

        test("Kometa builds movie collections with tautulli_popular, tautulli_top and tautulli_watched") {
            createTautulliHarness().use { harness ->
                // 11: three plays by one viewer, 12: two plays by two viewers, 13: one play, 14: too long ago
                repeat(3) { harness.play("11", "Akira", year = 1988) }
                harness.play("12", "Heat", year = 1995, userId = "u-1")
                harness.play("12", "Heat", year = 1995, userId = "u-2")
                harness.play("13", "Ran", year = 1985, daysAgo = 10)
                repeat(9) { harness.play("14", "Old", year = 1950, daysAgo = 40) }
                // Another library, and another server whose keys and sections mean something else
                repeat(9) { harness.play("15", "Elsewhere", year = 2000, sectionKey = "7") }
                repeat(9) { harness.play("13", "Ran", year = 1985, userId = "u-other", serverId = OTHER_SERVER_ID) }

                val plex = mapOf(11 to "movie", 12 to "movie", 13 to "movie", 14 to "movie", 15 to "movie")
                testApplication {
                    setupTautulliApp(harness)
                    val kometa = KometaTautulli.connect(client, harness.adminKey, 1, "movie", plex)

                    kometa.ratingKeys("popular") shouldContainExactly listOf(12, 11, 13)
                    kometa.ratingKeys("top") shouldContainExactly listOf(11, 12, 13)
                    kometa.ratingKeys("top", days = 5) shouldContainExactly listOf(11, 12)
                    kometa.ratingKeys("top", days = 60) shouldContainExactly listOf(14, 11, 12, 13)
                    kometa.ratingKeys("top", size = 1) shouldContainExactly listOf(11)
                    kometa.ratingKeys("popular", minimum = 2) shouldContainExactly listOf(12)
                    kometa.ratingKeys("top", allItems = true) shouldContainExactly listOf(15, 11, 12, 13)

                    val empty = KometaTautulli.connect(client, harness.adminKey, 99, "movie", plex)
                    runCatching { empty.ratingKeys("top") }.exceptionOrNull()?.message shouldBe "Tautulli Error: No items found"
                }
            }
        }

        test("Kometa builds show collections from episodes, also of ones that are no longer in the library") {
            createTautulliHarness().use { harness ->
                harness.cacheItem("201", "episode", "2", "Severance", "200")
                harness.cacheItem("202", "episode", "2", "Severance", "200")
                harness.cacheItem("301", "episode", "2", "Archer", "300")
                // Two shows with the same title
                harness.cacheItem("401", "episode", "2", "Ghosts", "400")
                harness.cacheItem("451", "episode", "2", "Ghosts", "450")

                harness.play("201", "Ep 1", "episode", "Severance", sectionKey = "2", userId = "u-1")
                harness.play("202", "Ep 2", "episode", "Severance", sectionKey = "2", userId = "u-2")
                // Deleted or added again since: found by title
                harness.play("299", "Ep 9", "episode", "Severance", sectionKey = "2", userId = "u-3")
                repeat(5) { harness.play("301", "Pilot", "episode", "Archer", sectionKey = "2") }
                // Played before Miru knew the library: the section comes from the library cache
                harness.play("301", "Pilot", "episode", "Archer", sectionKey = null)
                repeat(2) { harness.play("401", "Ghost 1", "episode", "Ghosts", sectionKey = "2") }
                harness.play("451", "Ghost 2", "episode", "Ghosts", sectionKey = "2")
                // Cannot be told apart by title, and not in the library at all
                repeat(9) { harness.play("499", "Ghost 3", "episode", "Ghosts", sectionKey = "2") }
                repeat(9) { harness.play("901", "Gone", "episode", "Removed Show", sectionKey = "2") }

                val plex = mapOf(200 to "show", 300 to "show", 400 to "show", 450 to "show") +
                    listOf(201, 202, 301, 401, 451).associateWith { "episode" }
                testApplication {
                    setupTautulliApp(harness)
                    val kometa = KometaTautulli.connect(client, harness.adminKey, 2, "show", plex)
                    kometa.ratingKeys("popular") shouldContainExactly listOf(200, 300, 400, 450)
                    kometa.ratingKeys("top") shouldContainExactly listOf(300, 200, 400, 450)
                    kometa.ratingKeys("popular", minimum = 3) shouldContainExactly listOf(200)
                    // Plays without a show do not take up a place in the list
                    kometa.ratingKeys("top", size = 1) shouldContainExactly listOf(300)
                }
            }
        }

        test("Kometa builds artist collections and reads the plays of tracks") {
            createTautulliHarness().use { harness ->
                harness.cacheItem("601", "track", "3", "Boards of Canada", "600")
                harness.cacheItem("701", "track", "3", "Autechre", "700")
                repeat(3) { harness.play("601", "Roygbiv", "track", "Boards of Canada", sectionKey = "3") }
                harness.play("701", "Gantz Graf", "track", "Autechre", sectionKey = "3", userId = "u-1")
                harness.play("701", "Gantz Graf", "track", "Autechre", sectionKey = "3", userId = "u-2")
                harness.play("11", "Akira", year = 1988)

                testApplication {
                    setupTautulliApp(harness)
                    val kometa = KometaTautulli.connect(client, harness.adminKey, 3, "artist", mapOf(600 to "artist", 700 to "artist"))
                    kometa.artistKeys("top") shouldContainExactly listOf(600, 700)
                    kometa.artistKeys("popular") shouldContainExactly listOf(700, 600)
                    kometa.trackCounts(after = "2026-01-01") shouldBe mapOf(701 to 2, 601 to 3)
                }
            }
        }

        test("get_home_stats answers one statistic, ranked by duration, for some users, from a position on") {
            createTautulliHarness().use { harness ->
                repeat(2) { harness.play("11", "Akira", year = 1988, watchedSec = 100) }
                harness.play("12", "Heat", year = 1995, watchedSec = 900, userId = "u-2")
                // Same title, other film
                harness.play("21", "Dune", year = 1984)
                harness.play("22", "Dune", year = 2021)
                // Added to the library again: one film, with its newest key
                harness.play("31", "Ran", year = 1985, daysAgo = 3)
                harness.play("32", "Ran", year = 1985, daysAgo = 2)
                harness.play("41", "News", mediaType = "live_tv", sectionKey = null)

                testApplication {
                    setupTautulliApp(harness)

                    suspend fun movies(vararg params: Pair<String, Any>): List<Triple<String, Int, Int>> {
                        val answer =
                            client.tautulli("apikey" to harness.adminKey, "cmd" to "get_home_stats", "stat_id" to "top_movies", *params)
                        val stat = answer.envelope().data.jsonArray.single().jsonObject
                        stat.getValue("stat_id").jsonPrimitive.content shouldBe "top_movies"
                        return stat.getValue("rows").jsonArray.map { it.jsonObject }.map { row ->
                            Triple(
                                row.getValue("title").jsonPrimitive.content,
                                row.getValue("rating_key").jsonPrimitive.int,
                                row.getValue("total_plays").jsonPrimitive.int,
                            )
                        }
                    }

                    movies() shouldContainExactly
                        listOf(
                            Triple("Akira", 11, 2),
                            Triple("Ran", 32, 2),
                            Triple("Dune", 22, 1),
                            Triple("Dune", 21, 1),
                            Triple("Heat", 12, 1),
                        )
                    movies("stats_type" to "duration", "stats_count" to 2).map { it.first } shouldContainExactly listOf("Ran", "Heat")
                    movies("stats_start" to 1, "stats_count" to 2).map { it.second } shouldContainExactly listOf(32, 22)
                    movies("user_id" to "1002").map { it.first } shouldContainExactly listOf("Heat")
                    movies("user_id" to "1002,1001", "stats_count" to 1).map { it.first } shouldContainExactly listOf("Akira")
                    movies("user_id" to "4711").shouldBeEmpty()
                }
            }
        }

        test("get_home_stats rows have every field of Tautulli's") {
            createTautulliHarness().use { harness ->
                harness.play("11", "Akira", year = 1988)
                testApplication {
                    setupTautulliApp(harness)
                    val stats =
                        client
                            .tautulli("apikey" to harness.adminKey, "cmd" to "get_home_stats")
                            .envelope()
                            .data.jsonArray
                            .map { it.jsonObject }
                    stats.map { it.getValue("stat_id").jsonPrimitive.content } shouldContainExactly
                        listOf("top_movies", "popular_movies", "top_tv", "popular_tv", "top_music", "popular_music", "top_users")

                    val (top, popular) = stats.take(2).map { it.getValue("rows").jsonArray.single().jsonObject }
                    val fields =
                        listOf(
                            "title", "year", "total_plays", "users_watched", "rating_key", "grandparent_rating_key", "last_play",
                            "grandparent_thumb", "thumb", "art", "section_id", "media_type", "content_rating", "rating", "labels",
                            "user", "friendly_name", "platform", "live", "guid", "row_id",
                        )
                    top.keys shouldContainAll fields + "total_duration"
                    popular.keys shouldContainAll fields
                    top.getValue("users_watched") shouldBe JsonPrimitive("")
                    popular.getValue("users_watched") shouldBe JsonPrimitive(1)
                    top.getValue("section_id") shouldBe JsonPrimitive(1)
                    top.getValue("total_duration") shouldBe JsonPrimitive(600)
                    top.getValue("thumb") shouldBe JsonPrimitive("/library/metadata/11/thumb/1")
                }
            }
        }

        test("get_history filters, sorts and pages, with rows like Tautulli's") {
            createTautulliHarness().use { harness ->
                harness.cacheItem("201", "episode", "2", "Severance", "200")
                harness.play("11", "Akira", year = 1988, daysAgo = 5)
                harness.play("12", "Heat", year = 1995, daysAgo = 4, userId = "u-2", watchedSec = 5_000)
                harness.play(
                    "201", "Good News", "episode", "Severance", year = 2022, sectionKey = "2", daysAgo = 3,
                    completionPercent = 45.0, isWatched = false,
                )
                harness.play("41", "News", mediaType = "live_tv", sectionKey = null, daysAgo = 2, isWatched = false)
                harness.play("11", "Akira", year = 1988, userId = "u-other", serverId = OTHER_SERVER_ID)

                testApplication {
                    setupTautulliApp(harness)

                    suspend fun history(vararg params: Pair<String, Any>): JsonObject {
                        val answer = client.tautulli("apikey" to harness.adminKey, "cmd" to "get_history", *params)
                        answer.status shouldBe HttpStatusCode.OK
                        return answer.envelope().data.jsonObject
                    }

                    suspend fun keys(vararg params: Pair<String, Any>): List<Int> =
                        history(*params).getValue("data").jsonArray.map { it.jsonObject.getValue("rating_key").jsonPrimitive.int }

                    keys() shouldContainExactly listOf(41, 201, 12, 11)
                    keys("order_dir" to "asc") shouldContainExactly listOf(11, 12, 201, 41)
                    keys("order_column" to "duration", "length" to 1) shouldContainExactly listOf(12)
                    keys("start" to 1, "length" to 2) shouldContainExactly listOf(201, 12)
                    keys("section_id" to 2) shouldContainExactly listOf(201)
                    keys("section_id" to "1,2") shouldContainExactly listOf(201, 12, 11)
                    keys("user_id" to 1002) shouldContainExactly listOf(12)
                    keys("user_id" to 4711).shouldBeEmpty()
                    keys("rating_key" to "11,12") shouldContainExactly listOf(12, 11)
                    keys("media_type" to "movie,episode") shouldContainExactly listOf(201, 12, 11)
                    keys("media_type" to "live") shouldContainExactly listOf(41)
                    keys("media_type" to "all").size shouldBe 4

                    val day = Instant.ofEpochMilli(NOW_MS - 4 * DAY_MS).atZone(ZoneOffset.UTC).toLocalDate()
                    keys("after" to day) shouldContainExactly listOf(41, 201, 12)
                    keys("before" to day) shouldContainExactly listOf(12, 11)
                    keys("after" to day, "before" to day) shouldContainExactly listOf(12)

                    val page = history("section_id" to 2, "draw" to 7)
                    page.getValue("recordsFiltered") shouldBe JsonPrimitive(1)
                    page.getValue("recordsTotal") shouldBe JsonPrimitive(4)
                    page.getValue("draw") shouldBe JsonPrimitive(7)

                    val row = page.getValue("data").jsonArray.single().jsonObject
                    row.keys shouldContainAll
                        listOf(
                            "reference_id", "row_id", "id", "date", "started", "stopped", "duration", "play_duration", "paused_counter",
                            "user_id", "user", "friendly_name", "user_thumb", "platform", "product", "player", "ip_address", "live",
                            "machine_id", "location", "secure", "relayed", "media_type", "rating_key", "parent_rating_key",
                            "grandparent_rating_key", "full_title", "title", "parent_title", "grandparent_title", "original_title",
                            "year", "media_index", "parent_media_index", "thumb", "originally_available_at", "guid",
                            "transcode_decision", "percent_complete", "watched_status", "group_count", "group_ids", "state",
                            "session_key",
                        )
                    row.getValue("user_id") shouldBe JsonPrimitive(1001)
                    row.getValue("user") shouldBe JsonPrimitive("alice")
                    row.getValue("friendly_name") shouldBe JsonPrimitive("Alice")
                    harness.users.updateAlias("u-1", "Ally", updatedAtMs = 2_000L).shouldBeRight()
                    history("section_id" to 2)
                        .getValue("data")
                        .jsonArray
                        .single()
                        .jsonObject
                        .getValue("friendly_name") shouldBe JsonPrimitive("Ally")
                    harness.users.updateAlias("u-1", null, updatedAtMs = 3_000L).shouldBeRight()
                    // With an account, the person goes by its name
                    harness.accounts
                        .insert(
                            AuthAccountRecord(
                                id = "acc-alice",
                                username = "alice-account",
                                usernameNormalized = "alice-account",
                                passwordHash = "",
                                role = "USER",
                                displayName = "Alice Liddell",
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()
                    harness.accounts.replaceLinkedMediaUserIds("acc-alice", setOf("u-1"), createdAtMs = 3_000L).shouldBeRight()
                    history("section_id" to 2)
                        .getValue("data")
                        .jsonArray
                        .single()
                        .jsonObject
                        .getValue("friendly_name") shouldBe JsonPrimitive("Alice Liddell")
                    row.getValue("grandparent_rating_key") shouldBe JsonPrimitive(200)
                    row.getValue("full_title") shouldBe JsonPrimitive("Severance - Good News")
                    row.getValue("transcode_decision") shouldBe JsonPrimitive("copy")
                    row.getValue("percent_complete") shouldBe JsonPrimitive(45)
                    // 45 % of a threshold of 80 %: past the second quarter
                    row.getValue("watched_status") shouldBe JsonPrimitive(0.5)
                    row.getValue("state") shouldBe JsonNull

                    val live = history("media_type" to "live").getValue("data").jsonArray.single().jsonObject
                    live.getValue("live") shouldBe JsonPrimitive(1)
                    live.getValue("watched_status") shouldBe JsonPrimitive(1)
                }
            }
        }

        test("serves Maintainerr metadata, children, users and scoped show history") {
            createTautulliHarness().use { harness ->
                harness.play("201", "First", mediaType = "episode")
                harness.play("202", "Second", mediaType = "episode")
                harness.play("999", "Unrelated")
                harness.users.upsert(
                    UserRecord(
                        id = "u-fallback",
                        serverId = SERVER_ID,
                        externalUserId = "1004",
                        username = "fallback",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
                harness.accounts.insert(
                    AuthAccountRecord(
                        id = "acc-alice",
                        username = "alice-account",
                        usernameNormalized = "alice-account",
                        passwordHash = "",
                        role = "USER",
                        displayName = "Alice Liddell",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
                harness.accounts.replaceLinkedMediaUserIds("acc-alice", setOf("u-1"), createdAtMs = 3_000L).shouldBeRight()
                val engine =
                    MockEngine { request ->
                        val body =
                            when (request.url.encodedPath) {
                                "/library/metadata/404" -> return@MockEngine respond("", HttpStatusCode.NotFound)
                                "/library/metadata/200" ->
                                    """
                                    {"MediaContainer":{"Metadata":[{"ratingKey":"200","type":"show",
                                    "title":"Series","addedAt":1750000000}]}}
                                    """.trimIndent()
                                "/library/metadata/200/children" -> {
                                    request.url.parameters["excludeAllLeaves"] shouldBe "1"
                                    """
                                    {"MediaContainer":{"totalSize":1,"Metadata":[{"ratingKey":"210","type":"season","title":"Season 1"}]}}
                                    """.trimIndent()
                                }
                                "/library/metadata/210/children" ->
                                    """
                                    {"MediaContainer":{"totalSize":1,"Metadata":[{"ratingKey":"201","type":"episode","title":"First"}]}}
                                    """.trimIndent()
                                "/library/metadata/200/allLeaves" ->
                                    when (request.url.parameters["X-Plex-Container-Start"]) {
                                        "0" -> """{"MediaContainer":{"totalSize":2,"Metadata":[{"ratingKey":"201","type":"episode"}]}}"""
                                        else -> """{"MediaContainer":{"totalSize":2,"Metadata":[{"ratingKey":"202","type":"episode"}]}}"""
                                    }
                                "/library/metadata/301/allLeaves" -> """{"MediaContainer":{"totalSize":2,"Metadata":[]}}"""
                                else -> return@MockEngine respond("", HttpStatusCode.ServiceUnavailable)
                            }
                        respond(body, headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
                    }
                createPlexHttpClient(engine = engine).use { plexClient ->
                    harness.plexAdapter =
                        PlexMediaServerAdapter(PlexConfig(baseUrl = "http://plex.local:32400", token = "test-key"), plexClient)
                    testApplication {
                        setupTautulliApp(harness)
                        suspend fun call(command: String, vararg parameters: Pair<String, Any>) =
                            client.tautulli("apikey" to harness.adminKey, "cmd" to command, *parameters)
                        val metadata = call("get_metadata", "rating_key" to "200").envelope().data.jsonObject
                        metadata.getValue("media_type") shouldBe JsonPrimitive("show")
                        metadata.getValue("added_at") shouldBe JsonPrimitive("1750000000")
                        val children = call("get_children_metadata", "rating_key" to "200").envelope().data.jsonObject
                        children.getValue("children_count") shouldBe JsonPrimitive(1)
                        val child = children.getValue("children_list").jsonArray.single().jsonObject
                        child.getValue("rating_key") shouldBe JsonPrimitive("210")
                        child.getValue("added_at") shouldBe JsonPrimitive("")
                        call("get_metadata", "rating_key" to "404").status shouldBe HttpStatusCode.NotFound
                        val users =
                            call("get_users").envelope().data.jsonArray.associate {
                                val user = it.jsonObject
                                user.getValue("user_id").jsonPrimitive.int to user.getValue("friendly_name")
                            }
                        users.keys shouldBe setOf(1001, 1002, 1003, 1004)
                        users[1001] shouldBe JsonPrimitive("Alice Liddell")
                        users[1004] shouldBe JsonPrimitive("fallback")
                        val show = call("get_history", "grandparent_rating_key" to "200").envelope().data.jsonObject
                        show.getValue("recordsFiltered") shouldBe JsonPrimitive(2)
                        val season = call("get_history", "parent_rating_key" to "210").envelope().data.jsonObject
                        season.getValue("data").jsonArray.single().jsonObject.getValue("rating_key") shouldBe JsonPrimitive(201)
                        for ((ratingKey, expectedCount) in listOf("201" to 1, "202" to 0)) {
                            val combined =
                                call(
                                    "get_history",
                                    "rating_key" to ratingKey,
                                    "parent_rating_key" to "210",
                                    "grandparent_rating_key" to "200",
                                ).envelope().data.jsonObject
                            combined.getValue("recordsFiltered") shouldBe JsonPrimitive(expectedCount)
                        }
                        val failure = call("get_history", "grandparent_rating_key" to "300")
                        failure.status.isSuccess() shouldBe false
                        failure.envelope().result shouldBe "error"
                        val incomplete = call("get_history", "grandparent_rating_key" to "301")
                        incomplete.status shouldBe HttpStatusCode.BadGateway
                        incomplete.envelope().result shouldBe "error"
                    }
                }
            }
        }

        test("returns bad gateway for commands that require a disconnected Plex adapter") {
            createTautulliHarness().use { harness ->
                testApplication {
                    setupTautulliApp(harness)
                    val commands =
                        listOf(
                            "get_metadata" to "rating_key",
                            "get_children_metadata" to "rating_key",
                            "get_history" to "parent_rating_key",
                            "get_history" to "grandparent_rating_key",
                        )
                    for ((command, parameter) in commands) {
                        val answer = client.tautulli("apikey" to harness.adminKey, "cmd" to command, parameter to "200")
                        answer.status shouldBe HttpStatusCode.BadGateway
                        answer.envelope().result shouldBe "error"
                    }
                }
            }
        }

        test("serves cached show history beyond 5,000 episodes via SQL and fails closed on live descendant overflow") {
            createTautulliHarness().use { harness ->
                harness.library
                    .upsertMediaItems(
                        buildList(5_005) {
                            for (n in 1..5_005) {
                                add(
                                    MediaItemCacheRecord(
                                        serverId = SERVER_ID,
                                        ratingKey = "9${n.toString().padStart(4, '0')}",
                                        sectionKey = "2",
                                        mediaType = "episode",
                                        title = "Episode $n",
                                        grandparentTitle = "Long Series",
                                        grandparentRatingKey = "123",
                                        addedAtMs = 1_000L,
                                        updatedAtMs = 1_000L,
                                    ),
                                )
                            }
                        },
                    ).shouldBeRight()
                harness.play("95005", "Episode 5005", mediaType = "episode", grandparentTitle = "Long Series")

                val engine =
                    MockEngine { request ->
                        val items =
                            when (request.url.encodedPath) {
                                "/library/metadata/401/children" ->
                                    (1..3_000).map { """{"ratingKey":"401$it","type":"episode"}""" }
                                "/library/metadata/402/children" ->
                                    (1..2_001).map { """{"ratingKey":"402$it","type":"episode"}""" }
                                else -> return@MockEngine respond("", HttpStatusCode.ServiceUnavailable)
                            }
                        val start = request.url.parameters["X-Plex-Container-Start"]?.toInt() ?: 0
                        val size = request.url.parameters["X-Plex-Container-Size"]?.toInt() ?: 200
                        val slice = items.drop(start).take(size)
                        val body = """{"MediaContainer":{"totalSize":${items.size},"Metadata":[${slice.joinToString(",")}]}}"""
                        respond(body, headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
                    }
                createPlexHttpClient(engine = engine).use { plexClient ->
                    harness.plexAdapter =
                        PlexMediaServerAdapter(PlexConfig(baseUrl = "http://plex.local:32400", token = "test-key"), plexClient)
                    testApplication {
                        setupTautulliApp(harness)

                        // Cached 5,005-episode show resolves via SQL without hitting Plex or dropping episode 95005
                        val show =
                            client
                                .tautulli("apikey" to harness.adminKey, "cmd" to "get_history", "grandparent_rating_key" to "123")
                                .also { it.status shouldBe HttpStatusCode.OK }
                                .envelope()
                                .data
                                .jsonObject
                        show.getValue("recordsFiltered") shouldBe JsonPrimitive(1)
                        show.getValue("data").jsonArray.single().jsonObject.getValue("rating_key") shouldBe JsonPrimitive(95005)

                        // Combined live parent_rating_key expansion exceeding 5,000 fails closed with 400
                        val overflow =
                            client.tautulli(
                                "apikey" to harness.adminKey,
                                "cmd" to "get_history",
                                "parent_rating_key" to "401,402",
                            )
                        overflow.status shouldBe HttpStatusCode.BadRequest
                        overflow.envelope().result shouldBe "error"
                    }
                }
            }
        }

        test("refuses filters that Miru does not support instead of answering more than asked for") {
            createTautulliHarness().use { harness ->
                harness.play("11", "Akira", year = 1988)
                testApplication {
                    setupTautulliApp(harness)
                    val refused =
                        listOf(
                            "get_history" to ("user" to "alice"),
                            "get_history" to ("search" to "Akira"),
                            "get_history" to ("guid" to "plex://movie/1"),
                            "get_history" to ("start_date" to "2026-01-01"),
                            "get_history" to ("transcode_decision" to "copy"),
                            "get_history" to ("media_type" to "collection"),
                            "get_history" to ("include_activity" to "1"),
                            "get_home_stats" to ("before" to "2026-01-01"),
                            "get_home_stats" to ("stat_id" to "top_platforms"),
                            "status" to ("check" to "database"),
                            "status" to ("out_type" to "xml"),
                        )
                    for ((command, param) in refused) {
                        val answer = client.tautulli("apikey" to harness.adminKey, "cmd" to command, param)
                        answer.status shouldBe HttpStatusCode.BadRequest
                        answer.envelope().result shouldBe "error"
                        answer.envelope().message shouldContain param.first
                        answer.envelope().data shouldBe JsonObject(emptyMap())
                    }
                    // Blank ones, as forms send them, and ones that do not change the answer
                    client
                        .tautulli(
                            "apikey" to harness.adminKey, "cmd" to "get_history", "grandparent_rating_key" to "",
                            "grouping" to "1", "include_activity" to "0", "whatever" to "x",
                        ).status shouldBe HttpStatusCode.OK
                }
            }
        }

        test("refuses values it cannot read") {
            createTautulliHarness().use { harness ->
                testApplication {
                    setupTautulliApp(harness)
                    val invalid =
                        listOf(
                            "get_home_stats" to ("time_range" to "month"),
                            "get_home_stats" to ("time_range" to "-1"),
                            "get_home_stats" to ("stats_count" to "10001"),
                            "get_home_stats" to ("stats_type" to "bytes"),
                            "get_history" to ("length" to "0"),
                            "get_history" to ("length" to "1001"),
                            "get_history" to ("start" to "-1"),
                            "get_history" to ("after" to "yesterday"),
                            "get_history" to ("parent_rating_key" to "210,invalid"),
                            "get_history" to ("grandparent_rating_key" to "invalid"),
                            "get_history" to ("parent_rating_key" to (1..51).joinToString(",")),
                            "get_history" to ("grandparent_rating_key" to (1..51).joinToString(",")),
                            "get_history" to ("order_column" to "ip_address"),
                            "get_history" to ("order_dir" to "up"),
                        )
                    for ((command, param) in invalid) {
                        val answer = client.tautulli("apikey" to harness.adminKey, "cmd" to command, param)
                        answer.status shouldBe HttpStatusCode.BadRequest
                        answer.envelope().message shouldContain param.first
                    }
                }
            }
        }

        test("answers every number and date at its limit, and refuses one past it instead of failing") {
            createTautulliHarness().use { harness ->
                testApplication {
                    setupTautulliApp(harness)
                    val accepted =
                        listOf(
                            "get_home_stats" to ("time_range" to "0"),
                            "get_home_stats" to ("time_range" to "36500"),
                            "get_home_stats" to ("stats_start" to "0"),
                            "get_home_stats" to ("stats_start" to "10000"),
                            "get_home_stats" to ("stats_count" to "0"),
                            "get_home_stats" to ("stats_count" to "10000"),
                            "get_history" to ("length" to "1"),
                            "get_history" to ("length" to "1000"),
                            "get_history" to ("start" to "0"),
                            "get_history" to ("start" to "${Int.MAX_VALUE}"),
                            "get_history" to ("draw" to "0"),
                            "get_history" to ("draw" to "${Int.MAX_VALUE}"),
                            "get_history" to ("after" to "0001-01-01"),
                            "get_history" to ("before" to "9999-12-31"),
                            "get_home_stats" to ("user_id" to (1..100).joinToString(",")),
                            "get_history" to ("user_id" to (1..100).joinToString(",")),
                            "get_history" to ("rating_key" to (1..100).joinToString(",")),
                            "get_history" to ("section_id" to (1..100).joinToString(",")),
                            "get_history" to ("media_type" to List(100) { "movie" }.joinToString(",")),
                        )
                    for ((command, param) in accepted) {
                        client.tautulli("apikey" to harness.adminKey, "cmd" to command, param).shouldHaveStatus(HttpStatusCode.OK)
                    }

                    val refused =
                        listOf(
                            "get_home_stats" to ("time_range" to "36501"),
                            "get_home_stats" to ("stats_start" to "-1"),
                            "get_home_stats" to ("stats_start" to "10001"),
                            "get_home_stats" to ("stats_count" to "-1"),
                            "get_home_stats" to ("user_id" to (1..101).joinToString(",")),
                            "get_history" to ("user_id" to (1..101).joinToString(",")),
                            "get_history" to ("rating_key" to (1..101).joinToString(",")),
                            "get_history" to ("section_id" to (1..101).joinToString(",")),
                            "get_history" to ("media_type" to List(101) { "movie" }.joinToString(",")),
                            "get_history" to ("parent_rating_key" to List(51) { "100" }.joinToString(",")),
                            "get_history" to ("grandparent_rating_key" to List(51) { "200" }.joinToString(",")),
                            "get_history" to ("start" to "2147483648"),
                            "get_history" to ("draw" to "-1"),
                            "get_history" to ("length" to "1.5"),
                            // ISO dates with years of more than 4 digits overflowed the start of the day: a 500
                            "get_history" to ("after" to "+999999999-12-31"),
                            "get_history" to ("before" to "+999999999-12-31"),
                            "get_history" to ("after" to "-999999999-01-01"),
                            "get_history" to ("after" to "+10000-01-01"),
                            "get_history" to ("before" to "2026-02-30"),
                            "get_history" to ("before" to "2026-1-31"),
                        )
                    for ((command, param) in refused) {
                        val answer = client.tautulli("apikey" to harness.adminKey, "cmd" to command, param)
                        answer.shouldHaveStatus(HttpStatusCode.BadRequest)
                        answer.envelope().result shouldBe "error"
                        answer.envelope().message shouldContain param.first
                    }
                }
            }
        }

        test("get_item_watch_time_stats sums up the plays of a movie, an episode or a show in Tautulli's windows") {
            createTautulliHarness().use { harness ->
                seedWatchTime(harness)
                testApplication {
                    setupTautulliApp(harness)

                    suspend fun windows(vararg params: Pair<String, Any>) =
                        client.tautulli("apikey" to harness.adminKey, "cmd" to "get_item_watch_time_stats", *params).windows()

                    windows("rating_key" to 100) shouldContainExactly
                        listOf(Triple(1, 600L, 1), Triple(7, 900L, 2), Triple(30, 1020L, 3), Triple(0, 1080L, 4))
                    // A window without watched time has no plays either, as in Tautulli
                    windows("rating_key" to 150) shouldContainExactly
                        listOf(Triple(1, 0L, 0), Triple(7, 0L, 0), Triple(30, 600L, 2), Triple(0, 600L, 2))
                    // A show: its cached episodes, and one no longer in the library, but not the other show of that title
                    windows("rating_key" to 500, "grouping" to 1) shouldContainExactly
                        listOf(Triple(1, 0L, 0), Triple(7, 600L, 1), Triple(30, 1200L, 2), Triple(0, 1800L, 3))
                    windows("rating_key" to 600) shouldContainExactly
                        listOf(Triple(1, 1200L, 2), Triple(7, 1200L, 2), Triple(30, 1200L, 2), Triple(0, 1200L, 2))
                    windows("rating_key" to 501, "query_days" to "0") shouldContainExactly listOf(Triple(0, 600L, 1))
                    windows("rating_key" to 100, "query_days" to "0, 365,1,1") shouldContainExactly
                        listOf(Triple(0, 1080L, 4), Triple(365, 1080L, 4), Triple(1, 600L, 1), Triple(1, 600L, 1))
                    windows("rating_key" to 999_999) shouldContainExactly
                        listOf(Triple(1, 0L, 0), Triple(7, 0L, 0), Triple(30, 0L, 0), Triple(0, 0L, 0))

                    // Live TV and clip plays are excluded from watch-time and item-user stats (even with matching show title)
                    val carolBefore =
                        client
                            .tautulli(
                                "apikey" to harness.adminKey,
                                "cmd" to "get_user_watch_time_stats",
                                "user_id" to 1003,
                                "query_days" to 1,
                            ).windows()
                    harness.play(
                        ratingKey = "9001",
                        title = "Live Broadcast",
                        mediaType = "live_tv",
                        grandparentTitle = "Severance",
                        sectionKey = null,
                        userId = "u-3",
                        daysAgo = 0,
                        watchedSec = 1800,
                    )
                    harness.play(
                        ratingKey = "9002",
                        title = "Trailer",
                        mediaType = "clip",
                        grandparentTitle = "Severance",
                        sectionKey = null,
                        userId = "u-1",
                        daysAgo = 0,
                        watchedSec = 120,
                    )
                    windows("rating_key" to 500) shouldContainExactly
                        listOf(Triple(1, 0L, 0), Triple(7, 600L, 1), Triple(30, 1200L, 2), Triple(0, 1800L, 3))
                    client
                        .tautulli("apikey" to harness.adminKey, "cmd" to "get_item_user_stats", "rating_key" to 500)
                        .envelope()
                        .data.jsonArray
                        .map { it.jsonObject.getValue("user_id") } shouldContainExactly
                        listOf(JsonPrimitive(1001), JsonPrimitive(1002))
                    client
                        .tautulli("apikey" to harness.adminKey, "cmd" to "get_user_watch_time_stats", "user_id" to 1003, "query_days" to 1)
                        .windows() shouldContainExactly carolBefore

                    // Shows are found as in get_home_stats
                    val topTv =
                        client
                            .tautulli("apikey" to harness.adminKey, "cmd" to "get_home_stats", "stat_id" to "top_tv", "time_range" to 30)
                            .envelope()
                            .data.jsonArray
                            .single()
                            .jsonObject
                            .getValue("rows")
                            .jsonArray
                            .map { it.jsonObject }
                    topTv.single { it.getValue("rating_key") == JsonPrimitive(500) }.getValue("total_plays") shouldBe JsonPrimitive(2)
                }
            }
        }

        test("get_item_user_stats answers who played an item, most plays and then most watched time first") {
            createTautulliHarness().use { harness ->
                seedWatchTime(harness)
                harness.users.findById("u-2").shouldBeRight()!!.let { bob ->
                    harness.users.upsert(bob.copy(displayName = " ", thumbUrl = "https://plex.tv/users/b0b/avatar")).shouldBeRight()
                }
                harness.users.findById("u-3").shouldBeRight()!!.let { carol ->
                    harness.users.upsert(carol.copy(thumbUrl = "/library/metadata/1/thumb")).shouldBeRight()
                }
                // Tautulli's friendly_name is its alias, so an alias set in Miru is what it answers
                harness.users.updateAlias("u-3", "Aunt Carol", updatedAtMs = 2_000L).shouldBeRight()
                testApplication {
                    setupTautulliApp(harness)

                    suspend fun users(ratingKey: Int): List<JsonObject> {
                        val response =
                            client.tautulli("apikey" to harness.adminKey, "cmd" to "get_item_user_stats", "rating_key" to ratingKey)
                        response.status shouldBe HttpStatusCode.OK
                        return response.envelope().data.jsonArray.map { it.jsonObject }
                    }

                    users(100) shouldContainExactly
                        listOf(
                            userStat("Alice", 1001, "", "alice", plays = 2, seconds = 720),
                            // A blank display name falls back to the username
                            userStat("bob", 1002, "https://plex.tv/users/b0b/avatar", "bob", plays = 1, seconds = 300),
                            userStat("Aunt Carol", 1003, "", "carol", plays = 1, seconds = 60),
                        )
                    users(500).map { it.getValue("user_id") to it.getValue("total_plays") } shouldContainExactly
                        listOf(JsonPrimitive(1001) to JsonPrimitive(2), JsonPrimitive(1002) to JsonPrimitive(1))
                    users(999_999).shouldBeEmpty()
                }
            }
        }

        test("get_user_watch_time_stats sums up the plays of a Plex account on the connected server") {
            createTautulliHarness().use { harness ->
                seedWatchTime(harness)
                testApplication {
                    setupTautulliApp(harness)

                    suspend fun windows(vararg params: Pair<String, Any>) =
                        client.tautulli("apikey" to harness.adminKey, "cmd" to "get_user_watch_time_stats", *params).windows()

                    // Alice's plays on the other server, under the same Plex account, are not counted
                    windows("user_id" to 1001) shouldContainExactly
                        listOf(Triple(1, 600L, 2), Triple(7, 1200L, 3), Triple(30, 1920L, 5), Triple(0, 2520L, 6))
                    windows("user_id" to 1001, "query_days" to 0, "grouping" to 1) shouldContainExactly listOf(Triple(0, 2520L, 6))
                    windows("user_id" to 4242) shouldContainExactly
                        listOf(Triple(1, 0L, 0), Triple(7, 0L, 0), Triple(30, 0L, 0), Triple(0, 0L, 0))
                }
            }
        }

        test("the watch time commands refuse what they cannot answer, and accept what has no effect in Miru") {
            createTautulliHarness().use { harness ->
                testApplication {
                    setupTautulliApp(harness)
                    val refused =
                        listOf(
                            listOf("cmd" to "get_item_watch_time_stats") to "rating_key",
                            listOf("cmd" to "get_item_watch_time_stats", "rating_key" to "abc") to "rating_key",
                            listOf("cmd" to "get_item_watch_time_stats", "rating_key" to "-1") to "rating_key",
                            listOf("cmd" to "get_item_watch_time_stats", "rating_key" to 1, "media_type" to "collection") to "media_type",
                            listOf("cmd" to "get_item_user_stats", "rating_key" to 1, "media_type" to "playlist") to "media_type",
                            listOf("cmd" to "get_item_watch_time_stats", "rating_key" to 1, "query_days" to "-1") to "query_days",
                            listOf("cmd" to "get_item_watch_time_stats", "rating_key" to 1, "query_days" to "36501") to "query_days",
                            listOf("cmd" to "get_item_watch_time_stats", "rating_key" to 1, "query_days" to "1,,x") to "query_days",
                            listOf(
                                "cmd" to "get_item_watch_time_stats",
                                "rating_key" to 1,
                                "query_days" to (1..51).joinToString(","),
                            ) to "query_days",
                            listOf("cmd" to "get_user_watch_time_stats", "user_id" to 1, "query_days" to "1.5") to "query_days",
                            listOf("cmd" to "get_item_user_stats") to "rating_key",
                            listOf("cmd" to "get_user_watch_time_stats") to "user_id",
                            listOf("cmd" to "get_user_watch_time_stats", "user_id" to "alice") to "user_id",
                        )
                    for ((params, parameter) in refused) {
                        val answer = client.tautulli("apikey" to harness.adminKey, *params.toTypedArray())
                        answer.status shouldBe HttpStatusCode.BadRequest
                        answer.envelope().result shouldBe "error"
                        answer.envelope().message shouldContain parameter
                    }

                    val accepted =
                        listOf(
                            listOf("cmd" to "get_item_watch_time_stats", "rating_key" to 1, "grouping" to 0, "include_archived" to 1),
                            listOf(
                                "cmd" to "get_item_watch_time_stats",
                                "rating_key" to 1,
                                "media_type" to "movie",
                                "query_days" to 36_500,
                            ),
                            listOf("cmd" to "get_item_user_stats", "rating_key" to 1, "grouping" to 1, "include_archived" to 0),
                            listOf("cmd" to "get_user_watch_time_stats", "user_id" to 1, "include_archived" to 1),
                        )
                    for (params in accepted) {
                        client.tautulli("apikey" to harness.adminKey, *params.toTypedArray()).status shouldBe HttpStatusCode.OK
                    }

                    for (command in listOf("get_item_watch_time_stats", "get_item_user_stats", "get_user_watch_time_stats")) {
                        client
                            .tautulli("apikey" to harness.userKey, "cmd" to command, "rating_key" to 1, "user_id" to 1)
                            .status shouldBe HttpStatusCode.Forbidden
                    }
                }
            }
        }

        test("Seerr connects, and shows the watch data of movies, shows and users") {
            createTautulliHarness().use { harness ->
                harness.cacheItem("501", "episode", "2", "Severance", "500")
                harness.cacheItem("502", "episode", "2", "Severance", "500")
                harness.play("100", "Arrival", userId = "u-1", daysAgo = 1)
                harness.play("900", "Song", "track", grandparentTitle = "Artist", sectionKey = "4", userId = "u-1", daysAgo = 1)
                harness.play("501", "Good News", "episode", grandparentTitle = "Severance", sectionKey = "2", userId = "u-1", daysAgo = 2)
                harness.play("502", "Half Loop", "episode", grandparentTitle = "Severance", sectionKey = "2", userId = "u-1", daysAgo = 3)
                // More than a page of one movie, so that Seerr has to read on to find more titles
                for (daysAgo in 4..113) harness.play("200", "Dune", userId = "u-1", daysAgo = daysAgo)
                harness.play("300", "Heat", userId = "u-1", daysAgo = 200)
                harness.play("501", "Good News", "episode", grandparentTitle = "Severance", sectionKey = "2", userId = "u-2", daysAgo = 5)
                harness.play("100", "Arrival", userId = "u-2", daysAgo = 40)

                testApplication {
                    setupTautulliApp(harness)
                    SeerrTautulli(client, "wrong-key").testConnection() shouldBe false
                    val seerr = SeerrTautulli(client, harness.adminKey)
                    seerr.testConnection() shouldBe true

                    seerr.mediaWatchData("100") shouldBe SeerrMediaWatchData(listOf(1001, 1002), 2, 1, 1)
                    seerr.mediaWatchData("500") shouldBe SeerrMediaWatchData(listOf(1001, 1002), 3, 3, 3)
                    seerr.mediaWatchData("200") shouldBe SeerrMediaWatchData(listOf(1001), 110, 4, 27)
                    seerr.mediaWatchData("777") shouldBe SeerrMediaWatchData(emptyList(), 0, 0, 0)

                    val arrival = SeerrMedia("100", "movie")
                    val dune = SeerrMedia("200", "movie")
                    val heat = SeerrMedia("300", "movie")
                    val severance = SeerrMedia("500", "tv")
                    val library = listOf(heat, SeerrMedia("400", "movie"), dune, severance, arrival)

                    val alice = seerr.userWatchData(1001, library)
                    alice.playCount shouldBe 115
                    alice.recentlyWatched shouldContainExactly listOf(arrival, severance, dune, heat)
                    alice.watchHistory.map { it.getValue("media_type").jsonPrimitive.content }.toSet() shouldBe setOf("movie", "episode")
                    // Two full pages, and an empty one
                    seerr.historyRequests shouldBe 3

                    seerr.userWatchData(1002, library).let { bob ->
                        bob.playCount shouldBe 2
                        bob.recentlyWatched shouldContainExactly listOf(severance, arrival)
                    }
                    seerr.userWatchData(4242, library).let { nobody ->
                        nobody.playCount shouldBe 0
                        nobody.recentlyWatched.shouldBeEmpty()
                    }
                }
            }
        }

        test("never logs the API key, and hides internal errors") {
            createTautulliHarness().use { harness ->
                val appender = ListAppender<ILoggingEvent>().apply { start() }
                val rootLogger = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
                val appLogger = LoggerFactory.getLogger("app.hononeko.miru") as Logger
                val previousLevel = appLogger.level
                appLogger.level = Level.DEBUG
                rootLogger.addAppender(appender)
                try {
                    testApplication {
                        setupTautulliApp(harness)
                        client.tautulli("apikey" to harness.adminKey, "cmd" to "get_home_stats").status shouldBe HttpStatusCode.OK
                        client.tautulli("apikey" to harness.adminKey, "cmd" to "nope").status shouldBe HttpStatusCode.BadRequest
                        client.tautulli("apikey" to "wrong-key-4711", "cmd" to "status").status shouldBe HttpStatusCode.Unauthorized

                        harness.plexAdapter = null
                        val down = client.tautulli("apikey" to harness.adminKey, "cmd" to "get_metadata", "rating_key" to "100")
                        down.status shouldBe HttpStatusCode.BadGateway
                        down.envelope().result shouldBe "error"
                        down.envelope().message shouldNotContain "secret upstream detail"
                    }
                } finally {
                    rootLogger.detachAppender(appender)
                    appLogger.level = previousLevel
                }
                val log = appender.list.joinToString("\n") { it.formattedMessage }
                log shouldContain "/tautulli/$SERVER_SLUG/api/v2"
                log shouldNotContain harness.adminKey
                log shouldNotContain "wrong-key-4711"
            }
        }

        test("scopes per-server basePath by slug or id, rejects invalid/non-Plex/unknown serverRef, and redirects Seerr info deep-links") {
            createTautulliHarness().use { harness ->
                harness.play("100", "Dune", year = 2021, userId = "u-1", serverId = SERVER_ID)
                harness.play("100", "Arrival", year = 2016, userId = "u-other", serverId = OTHER_SERVER_ID)

                testApplication {
                    setupTautulliApp(harness)

                    // By slug -> isolated to SERVER_ID
                    val bySlug =
                        client
                            .tautulli("apikey" to harness.adminKey, "cmd" to "get_history", serverRef = SERVER_SLUG)
                            .envelope()
                            .data.jsonObject
                            .getValue("data").jsonArray
                    bySlug.size shouldBe 1
                    bySlug.single().jsonObject.getValue("title").jsonPrimitive.content shouldBe "Dune"

                    // By immutable id -> isolated to OTHER_SERVER_ID
                    val byId =
                        client
                            .tautulli("apikey" to harness.adminKey, "cmd" to "get_history", serverRef = OTHER_SERVER_ID)
                            .envelope()
                            .data.jsonObject
                            .getValue("data").jsonArray
                    byId.size shouldBe 1
                    byId.single().jsonObject.getValue("title").jsonPrimitive.content shouldBe "Arrival"

                    // Unknown serverRef -> 404 Tautulli error envelope
                    val unknown = client.tautulli("apikey" to harness.adminKey, "cmd" to "status", serverRef = "no-such-plex")
                    unknown.status shouldBe HttpStatusCode.NotFound
                    unknown.envelope().result shouldBe "error"

                    // Invalid serverRef -> 400 Tautulli error envelope
                    val invalidRef = client.tautulli("apikey" to harness.adminKey, "cmd" to "status", serverRef = "bad.ref")
                    invalidRef.status shouldBe HttpStatusCode.BadRequest
                    invalidRef.envelope().result shouldBe "error"

                    // Non-Plex (Jellyfin) serverRef -> 400 Tautulli error envelope
                    val jellyfin = client.tautulli("apikey" to harness.adminKey, "cmd" to "status", serverRef = JELLYFIN_SERVER_SLUG)
                    jellyfin.status shouldBe HttpStatusCode.BadRequest
                    jellyfin.envelope().result shouldBe "error"
                    jellyfin.envelope().message shouldContain "Plex"

                    // Seerr deep-link redirect resolves slug and id to /history?media=...&serverId=...
                    val noRedirectClient = createClient { followRedirects = false }
                    val deepLinkBySlug = noRedirectClient.get("/tautulli/$SERVER_SLUG/info?rating_key=100")
                    deepLinkBySlug.status shouldBe HttpStatusCode.Found
                    deepLinkBySlug.headers[HttpHeaders.Location] shouldBe "/history?media=100&serverId=$SERVER_ID"

                    val deepLinkByOther = noRedirectClient.get("/tautulli/$OTHER_SERVER_SLUG/info?rating_key=100")
                    deepLinkByOther.status shouldBe HttpStatusCode.Found
                    deepLinkByOther.headers[HttpHeaders.Location] shouldBe "/history?media=100&serverId=$OTHER_SERVER_ID"

                    val missingKey = noRedirectClient.get("/tautulli/$SERVER_SLUG/info")
                    missingKey.status shouldBe HttpStatusCode.Found
                    missingKey.headers[HttpHeaders.Location] shouldBe "/info?serverId=$SERVER_ID"

                    val badKey = noRedirectClient.get("/tautulli/$SERVER_SLUG/info?rating_key=bad%20key")
                    badKey.status shouldBe HttpStatusCode.Found
                    badKey.headers[HttpHeaders.Location] shouldContain "/info?rating_key="

                    noRedirectClient.get("/tautulli/unknown-srv/info?rating_key=100").status shouldBe HttpStatusCode.NotFound
                    noRedirectClient.get("/tautulli/$JELLYFIN_SERVER_SLUG/info?rating_key=100").status shouldBe HttpStatusCode.BadRequest
                }
            }
        }
    })
