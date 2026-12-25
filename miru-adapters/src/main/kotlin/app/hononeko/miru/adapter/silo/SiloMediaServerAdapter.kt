package app.hononeko.miru.adapter.silo

import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.ArtworkFetchOptions
import app.hononeko.miru.adapter.HistoryExportCapability
import app.hononeko.miru.adapter.LibraryCatalogCapability
import app.hononeko.miru.adapter.LibraryItemInfo
import app.hononeko.miru.adapter.LibraryItemType
import app.hononeko.miru.adapter.LibraryItemsPage
import app.hononeko.miru.adapter.LibrarySectionInfo
import app.hononeko.miru.adapter.LibrarySectionType
import app.hononeko.miru.adapter.MediaDetailsCapability
import app.hononeko.miru.adapter.MediaItemDetails
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.MediaServerEvent
import app.hononeko.miru.adapter.MediaServerHistoryPage
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.MediaUser
import app.hononeko.miru.adapter.MediaUserLibraryAccess
import app.hononeko.miru.adapter.MediaUserRoster
import app.hononeko.miru.adapter.RealtimeEventSource
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.adapter.SessionControlCapability
import app.hononeko.miru.adapter.UserRosterCapability
import app.hononeko.miru.adapter.http.DEFAULT_MEDIA_SERVER_CONNECT_TIMEOUT_MS
import app.hononeko.miru.adapter.http.DEFAULT_MEDIA_SERVER_REQUEST_TIMEOUT_MS
import app.hononeko.miru.adapter.http.ForbiddenErrorPolicy
import app.hononeko.miru.adapter.http.MAX_ARTWORK_DIMENSION
import app.hononeko.miru.adapter.http.MediaServerHttpClient
import app.hononeko.miru.adapter.http.ServerOrigin
import app.hononeko.miru.adapter.http.createMediaServerRestHttpClient
import app.hononeko.miru.adapter.http.readBoundedArtworkBytes
import app.hononeko.miru.adapter.http.requireAllowedHttpOrigin
import app.hononeko.miru.domain.BoundedTtlCache
import app.hononeko.miru.domain.deriveSiloSeriesId
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.left
import arrow.core.raise.either
import arrow.core.raise.ensure
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import org.slf4j.LoggerFactory
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

private const val SILO_MAX_PAGE_LIMIT = 200
private const val MAX_CURSOR_PAGES = 500
private const val MAX_CURSOR_CACHE_ENTRIES = 64
private const val MAX_SECTION_CACHE_ENTRIES = 256
private const val CATALOG_CURSOR_CACHE_TTL_MS = 10L * 60L * 1_000L
private const val EPISODE_COUNT_CACHE_TTL_MS = 60_000L
private const val LIBRARIES_FORBIDDEN_CACHE_TTL_MS = 10L * 60L * 1_000L
private const val MAX_PENDING_CHANGED_IDS_PER_SECTION = 200
private const val CONTENT_IDS_BATCH_SIZE = 50
private const val MAX_RATE_LIMIT_RETRIES = 6
private const val MAX_ARTWORK_BUSY_RETRIES = 2
private const val MAX_ARTWORK_BUSY_RETRY_AFTER_SECONDS = 10L
private const val ARTWORK_BUSY_MAX_DELAY_MS = 5_000L
private const val RATE_LIMIT_BASE_DELAY_MS = 500L
private const val RATE_LIMIT_MAX_DELAY_MS = 15_000L
private const val RATE_LIMIT_MIN_DELAY_MS = 100L
private const val MILLIS_PER_SECOND = 1_000L
private const val MAX_SESSION_ID_LENGTH = 256
private const val MAX_TERMINATE_REASON_LENGTH = 500
private const val MAX_HISTORY_CURSOR_LENGTH = 4_096
private const val HISTORY_CURSOR_PREFIX = "silo:v1:"
private const val ASCII_SPACE = 0x20
private const val ASCII_DEL = 0x7F
private const val ARTWORK_ACCEPT_HEADER = "image/jpeg, image/png, image/webp, image/*;q=0.8"
private const val ARTWORK_WEBP_ACCEPT_HEADER = "image/webp, image/jpeg, image/png, image/*;q=0.8"
private const val DEFAULT_ARTWORK_CONTENT_TYPE = "image/jpeg"
private const val ITEM_POSTERS_PREFIX = "/api/v2/item-posters/"
private val ARTWORK_REDIRECT_STATUSES =
    setOf(
        HttpStatusCode.MovedPermanently,
        HttpStatusCode.Found,
        HttpStatusCode.SeeOther,
        HttpStatusCode.TemporaryRedirect,
        HttpStatusCode.PermanentRedirect,
    )

fun siloAllowedRestOrigins(baseUrl: String): Set<ServerOrigin> =
    setOfNotNull(ServerOrigin.fromHttpUrl(baseUrl))

fun createSiloHttpClient(
    engine: HttpClientEngine? = null,
    requestTimeoutMs: Long = DEFAULT_MEDIA_SERVER_REQUEST_TIMEOUT_MS,
    connectTimeoutMs: Long = DEFAULT_MEDIA_SERVER_CONNECT_TIMEOUT_MS,
    allowedOrigins: Set<ServerOrigin>? = null,
): HttpClient =
    createMediaServerRestHttpClient(
        engine = engine,
        requestTimeoutMs = requestTimeoutMs,
        connectTimeoutMs = connectTimeoutMs,
        allowedOrigins = allowedOrigins,
        installJsonNegotiation = true,
    )

/**
 * [MediaServerAdapter] implementation targeting Silo's native `/api/v2` API contract.
 *
 * Compatible with both unscoped administrator API keys and least-privilege scoped monitoring keys
 * (`admin:monitor:read`, plus optional `admin:sessions:control` for stream termination).
 */
@Suppress("TooManyFunctions")
class SiloMediaServerAdapter(
    private val config: SiloConfig,
    httpClient: HttpClient = createSiloHttpClient(),
    private val eventSource: Flow<MediaServerEvent> = emptyFlow(),
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val sleepMs: suspend (Long) -> Unit = { delay(it) },
) : MediaServerAdapter,
    LibraryCatalogCapability,
    UserRosterCapability,
    SessionControlCapability,
    MediaDetailsCapability,
    HistoryExportCapability,
    RealtimeEventSource {
    override val serverType: String = PROVIDER_NAME
    override val capabilities: MediaServerCapabilities = SiloMediaServerProvider.CAPABILITIES

    override suspend fun fetchMediaChildren(
        ratingKey: String,
        allLeaves: Boolean,
    ): Either<MiruError, List<MediaItemDetails>> =
        super<MediaDetailsCapability>.fetchMediaChildren(ratingKey = ratingKey, allLeaves = allLeaves)

    private val logger = LoggerFactory.getLogger(SiloMediaServerAdapter::class.java)
    private val baseUrl: String = config.baseUrl.trimEnd('/')
    private val allowedOrigins: Set<ServerOrigin> = siloAllowedRestOrigins(baseUrl)
    private val authHeaderValue: String = "Bearer ${config.apiKey}"

    private data class CursorCacheKey(
        val sectionKey: String,
        val siloType: String?,
        val limit: Int,
    )

    private data class CursorCheckpoint(
        val nextOffset: Int,
        val cursor: String,
    )

    private data class UsersWithProfiles(
        val users: List<SiloAdminUserDto>,
        val profilesByUserId: Map<String, List<SiloAccountProfileDto>>,
        val failedProfileAccountIds: Set<String>,
    )

    private sealed interface ArtworkAttemptOutcome {
        data class Done(
            val result: Either<MiruError, ArtworkData>,
        ) : ArtworkAttemptOutcome

        data class RetryAfter(
            val delayMs: Long,
            val recordGlobalCooldown: Boolean,
        ) : ArtworkAttemptOutcome

        data class Redirect(
            val location: String,
        ) : ArtworkAttemptOutcome
    }

    private val sharedHttp =
        MediaServerHttpClient(
            provider = PROVIDER_NAME,
            displayName = SiloMediaServerProvider.DISPLAY_NAME,
            httpClient = httpClient,
            allowedOrigins = allowedOrigins,
            forbiddenPolicy = ForbiddenErrorPolicy.UPSTREAM_AUTH,
            sanitizeMessage = ::sanitizeMessage,
            applyDefaultHeaders = { header(HttpHeaders.Authorization, authHeaderValue) },
            maxRateLimitRetries = MAX_RATE_LIMIT_RETRIES,
            rateLimitBaseDelayMs = RATE_LIMIT_BASE_DELAY_MS,
            rateLimitMaxDelayMs = RATE_LIMIT_MAX_DELAY_MS,
            rateLimitMinDelayMs = RATE_LIMIT_MIN_DELAY_MS,
            clockMs = clockMs,
            sleepMs = sleepMs,
        )

    private val catalogCursors =
        BoundedTtlCache<CursorCacheKey, CursorCheckpoint>(
            maxEntries = MAX_CURSOR_CACHE_ENTRIES,
            defaultTtlMs = CATALOG_CURSOR_CACHE_TTL_MS,
            clock = clockMs,
        )
    private val sectionTitleById =
        BoundedTtlCache<String, String>(
            maxEntries = MAX_SECTION_CACHE_ENTRIES,
            clock = clockMs,
        )
    private val resolvedSectionTypeById =
        BoundedTtlCache<String, LibrarySectionType>(
            maxEntries = MAX_SECTION_CACHE_ENTRIES,
            clock = clockMs,
        )
    private val insightTitleCountBySection =
        BoundedTtlCache<String, Int>(
            maxEntries = MAX_SECTION_CACHE_ENTRIES,
            clock = clockMs,
        )
    private val pendingChangedIdsBySection =
        BoundedTtlCache<String, MutableSet<String>>(
            maxEntries = MAX_CURSOR_CACHE_ENTRIES,
            clock = clockMs,
        )
    private val episodeCountCache =
        BoundedTtlCache<String, Int>(
            maxEntries = MAX_CURSOR_CACHE_ENTRIES,
            defaultTtlMs = EPISODE_COUNT_CACHE_TTL_MS,
            clock = clockMs,
        )
    private val librariesForbiddenUntilMs = AtomicLong(0L)

    override suspend fun checkHealth(): Either<MiruError, ServerIdentity> =
        either {
            // Verify administrator / monitoring API key first so invalid credentials fail fast with 401/403.
            executeJsonGet<SiloServerStatusDto>(
                url = "$baseUrl/api/v2/admin/server/status",
                operation = "check server health",
                notFoundResource = "Silo server status",
            ).map {}.bind()

            val identity =
                executeJsonGet<SiloServerIdentityDto>(
                    url = "$baseUrl/api/v2/system/identity",
                    operation = "fetch server identity",
                    notFoundResource = "Silo server identity",
                ).bind()

            val info =
                executeJsonGet<SiloSystemInfoDto>(
                    url = "$baseUrl/api/v2/system/info",
                    operation = "fetch system info",
                    notFoundResource = "Silo system info",
                ).bind()

            val branding =
                executeJsonGet<SiloBrandingDto>(
                    url = "$baseUrl/api/v2/theme/branding",
                    operation = "fetch server branding",
                    notFoundResource = "Silo branding",
                ).getOrNull()

            SiloMapper.mapServerIdentity(identity = identity, info = info, branding = branding)
        }

    override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> =
        either {
            val all = mutableListOf<SiloAdminSessionDto>()
            var cursor: String? = null
            var pages = 0
            while (pages < MAX_CURSOR_PAGES) {
                pages++
                val page =
                    executeJsonGet<SiloSessionCollectionDto>(
                        url = "$baseUrl/api/v2/admin/sessions",
                        operation = "fetch active sessions",
                        notFoundResource = "Silo sessions",
                    ) {
                        parameter("limit", SILO_MAX_PAGE_LIMIT)
                        if (cursor != null) {
                            parameter("cursor", cursor)
                        }
                    }.bind()
                all += page.items
                val nextCursor = page.page?.nextCursor?.trim()?.takeIf { it.isNotEmpty() }
                if (page.page?.hasMore != true || nextCursor == null || nextCursor == cursor) {
                    break
                }
                cursor = nextCursor
            }
            SiloMapper.mapSessions(all)
        }

    override suspend fun fetchUsers(): Either<MiruError, List<MediaUser>> =
        either {
            val loaded = fetchUsersWithProfiles().bind()
            SiloMapper.mapUsersAndProfiles(
                users = loaded.users,
                profilesByUserId = loaded.profilesByUserId,
                skippedAccountIds = loaded.failedProfileAccountIds,
            )
        }

    override suspend fun fetchUserRoster(): Either<MiruError, MediaUserRoster> =
        either {
            val loaded = fetchUsersWithProfiles().bind()
            val users =
                SiloMapper.mapUsersAndProfiles(
                    users = loaded.users,
                    profilesByUserId = loaded.profilesByUserId,
                    skippedAccountIds = loaded.failedProfileAccountIds,
                )
            MediaUserRoster(users = users, complete = loaded.failedProfileAccountIds.isEmpty())
        }

    override suspend fun fetchUserLibraryAccess(): Either<MiruError, List<MediaUserLibraryAccess>> =
        either {
            val loaded = fetchUsersWithProfiles().bind()
            SiloMapper.mapUserLibraryAccess(
                users = loaded.users,
                profilesByUserId = loaded.profilesByUserId,
                skippedAccountIds = loaded.failedProfileAccountIds,
            )
        }

    override suspend fun fetchLibrarySections(): Either<MiruError, List<LibrarySectionInfo>> =
        either {
            val sections =
                if (clockMs() < librariesForbiddenUntilMs.get()) {
                    fetchLibrarySectionsFromInsights().bind()
                } else {
                    val primary =
                        executeJsonGet<SiloLibraryCollectionDto>(
                            url = "$baseUrl/api/v2/libraries",
                            operation = "fetch library sections",
                            notFoundResource = "Silo libraries",
                        )
                    primary.fold(
                        ifLeft = { err ->
                            // Scoped `admin:monitor:read` keys cannot read `/api/v2/libraries`, so fall back to
                            // `/api/v2/admin/insights/library`, which is admitted by `admin:monitor:read`.
                            if (err is MiruError.UpstreamAuthError && err.message.contains("403")) {
                                librariesForbiddenUntilMs.set(clockMs() + LIBRARIES_FORBIDDEN_CACHE_TTL_MS)
                                fetchLibrarySectionsFromInsights().bind()
                            } else {
                                raise(err)
                            }
                        },
                        ifRight = {
                            val mapped = SiloMapper.mapLibrarySections(it.items)
                            mapped.forEach { sec ->
                                if (sec.type != LibrarySectionType.OTHER) {
                                    putResolvedSectionType(sec.sectionKey, sec.type)
                                }
                            }
                            mapped
                        },
                    )
                }
            sections.forEach { sectionTitleById.put(it.sectionKey, it.title) }
            sections
        }

    override suspend fun fetchLibraryCount(
        sectionKey: String,
        itemType: LibraryItemType?,
    ): Either<MiruError, Int> =
        either {
            val normalizedSectionKey = validateId(sectionKey, "sectionKey").bind()
            when (itemType) {
                LibraryItemType.ARTIST,
                LibraryItemType.ALBUM,
                -> return@either 0

                LibraryItemType.TRACK -> return@either insightTitleCountBySection.get(normalizedSectionKey) ?: 0

                LibraryItemType.SEASON -> {
                    val seasons = linkedSetOf<Pair<String, Int>>()
                    var totalEpisodes = 0
                    forEachCatalogPage(sectionKey = sectionKey, siloType = SILO_TYPE_EPISODE, includePeople = false) { items ->
                        totalEpisodes += items.size
                        for (item in items) {
                            val seriesId = item.seriesId?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                            val seasonNum = item.seasonNumber ?: continue
                            seasons += seriesId to seasonNum
                        }
                    }.bind()
                    putEpisodeCountSnapshot(sectionKey, totalEpisodes)
                    return@either seasons.size
                }

                LibraryItemType.EPISODE -> {
                    consumeFreshEpisodeCount(sectionKey)?.let { return@either it }
                    var count = 0
                    forEachCatalogPage(sectionKey = sectionKey, siloType = SILO_TYPE_EPISODE, includePeople = false) { items ->
                        count += items.size
                    }.bind()
                    return@either count
                }

                else -> {
                    val siloType = mapSiloCatalogType(itemType)
                    var count = 0
                    forEachCatalogPage(sectionKey = sectionKey, siloType = siloType, includePeople = false) { items ->
                        count += items.size
                    }.bind()
                    count
                }
            }
        }

    override suspend fun fetchLibraryItems(
        sectionKey: String,
        start: Int,
        size: Int,
        itemType: LibraryItemType?,
    ): Either<MiruError, LibraryItemsPage> =
        either {
            validateId(sectionKey, "sectionKey").map {}.bind()
            ensure(start >= 0) {
                MiruError.ValidationError(
                    message = "Invalid pagination offset",
                    fieldErrors = mapOf("start" to "must be greater than or equal to 0"),
                )
            }
            ensure(size > 0) {
                MiruError.ValidationError(
                    message = "Invalid pagination size",
                    fieldErrors = mapOf("size" to "must be greater than 0"),
                )
            }
            if (isUnsupportedCatalogType(itemType)) {
                return@either LibraryItemsPage(totalSize = 0, offset = start, items = emptyList())
            }

            val limit = size.coerceAtMost(SILO_MAX_PAGE_LIMIT)
            val siloType = mapSiloCatalogType(itemType)
            val includePeople = siloType != SILO_TYPE_EPISODE
            val cacheKey = CursorCacheKey(sectionKey = sectionKey, siloType = siloType, limit = limit)

            val checkpoint = if (start > 0) catalogCursors.get(cacheKey) else null
            if (start == 0) {
                catalogCursors.remove(cacheKey)
            }

            if (start == 0 || checkpoint?.nextOffset == start) {
                val page =
                    fetchAdminCatalogPage(
                        sectionKey = sectionKey,
                        siloType = siloType,
                        limit = limit,
                        cursor = checkpoint?.cursor,
                        includePeople = includePeople,
                    ).bind()
                val mapped = page.items.mapNotNull { SiloMapper.mapLibraryItem(sectionKey, it) }
                val nextCursor = page.page?.nextCursor?.trim()?.takeIf { it.isNotEmpty() }
                val hasMore = page.page?.hasMore == true && nextCursor != null && nextCursor != checkpoint?.cursor
                if (hasMore && mapped.isNotEmpty()) {
                    putCursorCheckpoint(cacheKey, CursorCheckpoint(nextOffset = start + mapped.size, cursor = nextCursor))
                } else {
                    catalogCursors.remove(cacheKey)
                }
                val reportedTotal = if (hasMore && mapped.isNotEmpty()) start + mapped.size + 1 else start + mapped.size
                return@either LibraryItemsPage(
                    totalSize = reportedTotal,
                    offset = start,
                    items = mapped,
                )
            }

            // Random offset without a matching cursor checkpoint: walk pages from 0 and slice cleanly.
            val collected = mutableListOf<LibraryItemInfo>()
            var seen = 0
            var hasMoreAfterSlice = false
            var cursor: String? = null
            var pages = 0
            while (pages < MAX_CURSOR_PAGES) {
                pages++
                val page =
                    fetchAdminCatalogPage(
                        sectionKey = sectionKey,
                        siloType = siloType,
                        limit = SILO_MAX_PAGE_LIMIT,
                        cursor = cursor,
                        includePeople = includePeople,
                    ).bind()
                for (dto in page.items) {
                    if (seen >= start && collected.size < size) {
                        SiloMapper.mapLibraryItem(sectionKey, dto)?.let { collected += it }
                    }
                    seen++
                }
                val nextCursor = page.page?.nextCursor?.trim()?.takeIf { it.isNotEmpty() }
                val pageHasMore = page.page?.hasMore == true && nextCursor != null && nextCursor != cursor
                if (seen >= start + size) {
                    hasMoreAfterSlice = pageHasMore || seen > start + size
                    break
                }
                if (!pageHasMore) break
                cursor = nextCursor
            }
            val reportedTotal = if (hasMoreAfterSlice) start + collected.size + 1 else seen
            LibraryItemsPage(
                totalSize = reportedTotal,
                offset = start,
                items = collected,
            )
        }

    override suspend fun fetchRecentLibraryItems(
        sectionKey: String,
        start: Int,
        size: Int,
        itemType: LibraryItemType?,
    ): Either<MiruError, LibraryItemsPage> =
        either {
            validateId(sectionKey, "sectionKey").map {}.bind()
            ensure(start >= 0) {
                MiruError.ValidationError(
                    message = "Invalid pagination offset",
                    fieldErrors = mapOf("start" to "must be greater than or equal to 0"),
                )
            }
            ensure(size > 0) {
                MiruError.ValidationError(
                    message = "Invalid pagination size",
                    fieldErrors = mapOf("size" to "must be greater than 0"),
                )
            }
            if (isUnsupportedCatalogType(itemType)) {
                return@either LibraryItemsPage(totalSize = 0, offset = start, items = emptyList())
            }

            if (start != 0) {
                return@either fetchLibraryItems(sectionKey, start, size, itemType).bind()
            }

            val changedIds = drainPendingChangedIds(sectionKey)
            if (changedIds.isEmpty()) {
                return@either fetchLibraryItems(sectionKey, start = 0, size = size, itemType = itemType).bind()
            }

            val siloType = mapSiloCatalogType(itemType)
            val includePeople = siloType != SILO_TYPE_EPISODE
            val changedItems =
                fetchCatalogItemsByIds(changedIds, includePeople = includePeople)
                    .getOrNull()
                    .orEmpty()
                    .filter { dto -> siloType == null || dto.type.trim().equals(siloType, ignoreCase = true) }
                    .mapNotNull { dto -> SiloMapper.mapLibraryItem(sectionKey, dto) }

            val basePage = fetchLibraryItems(sectionKey, start = 0, size = size, itemType = itemType).bind()
            if (changedItems.isEmpty()) {
                return@either basePage
            }
            val merged = LinkedHashMap<String, LibraryItemInfo>(changedItems.size + basePage.items.size)
            for (item in changedItems) {
                merged.putIfAbsent(item.ratingKey, item)
            }
            for (item in basePage.items) {
                if (merged.size >= size && item.ratingKey !in merged) break
                merged.putIfAbsent(item.ratingKey, item)
            }
            val items = merged.values.toList()
            LibraryItemsPage(
                totalSize = maxOf(basePage.totalSize, items.size),
                offset = 0,
                items = items,
            )
        }

    override suspend fun fetchMediaDetails(ratingKey: String): Either<MiruError, MediaItemDetails> =
        either {
            validateId(ratingKey, "ratingKey").map {}.bind()
            val normalizedKey = ratingKey.trim()
            val item =
                fetchCatalogItemById(normalizedKey, includePeople = true).bind()
                    ?: raise(MiruError.NotFound(resource = "Media", id = normalizedKey))

            val parentSeries =
                if (SiloMapper.mapMediaType(item.type) == MediaType.EPISODE) {
                    val seriesId = item.seriesId?.trim()?.takeIf { it.isNotEmpty() }
                    if (seriesId != null) {
                        fetchCatalogItemById(seriesId, includePeople = true).getOrNull()
                    } else {
                        null
                    }
                } else {
                    null
                }

            val sectionId = item.libraryIds?.firstOrNull { it.isNotBlank() }?.trim()
            val sectionTitle = sectionId?.let { sectionTitleById.get(it) }
            SiloMapper.mapMediaItemDetails(
                item = item,
                parentSeries = parentSeries,
                librarySectionTitle = sectionTitle,
            )
        }

    override suspend fun fetchMediaSectionKey(ratingKey: String): Either<MiruError, String?> =
        either {
            validateId(ratingKey, "ratingKey").map {}.bind()
            val normalizedKey = ratingKey.trim()
            val item = fetchCatalogItemById(normalizedKey, includePeople = false).bind()
            val directSection = item?.libraryIds?.firstOrNull { it.isNotBlank() }?.trim()
            if (directSection != null || item != null) {
                return@either directSection
            }
            val fallbackSeriesId = deriveSiloSeriesId(normalizedKey) ?: return@either null
            fetchCatalogItemById(fallbackSeriesId, includePeople = false)
                .bind()
                ?.libraryIds
                ?.firstOrNull { it.isNotBlank() }
                ?.trim()
        }

    override fun mediaArtworkPath(
        ratingKey: String,
        isBackdrop: Boolean,
    ): String {
        val encoded = URLEncoder.encode(ratingKey.trim(), StandardCharsets.UTF_8)
        return if (isBackdrop) {
            "$ITEM_POSTERS_PREFIX$encoded?kind=backdrop"
        } else {
            "$ITEM_POSTERS_PREFIX$encoded"
        }
    }

    override suspend fun fetchArtwork(
        path: String,
        width: Int?,
        height: Int?,
    ): Either<MiruError, ArtworkData> =
        fetchArtwork(path = path, width = width, height = height, options = ArtworkFetchOptions())

    override suspend fun fetchArtwork(
        path: String,
        width: Int?,
        height: Int?,
        options: ArtworkFetchOptions,
    ): Either<MiruError, ArtworkData> =
        either {
            validateArtworkParams(path = path, width = width, height = height).bind()

            val syntheticContentId = extractUnsignedPosterContentId(path)
            val targetPath =
                if (syntheticContentId != null) {
                    resolveFreshPosterPath(syntheticContentId).bind()
                        ?: raise(MiruError.NotFound(resource = "Artwork", id = path))
                } else {
                    path
                }

            val acceptHeader = if (options.preferWebp) ARTWORK_WEBP_ACCEPT_HEADER else ARTWORK_ACCEPT_HEADER
            val primaryAttempt = fetchArtworkBytes(targetPath, acceptHeader)

            if (primaryAttempt is Either.Left &&
                syntheticContentId == null &&
                isRefreshableSignedPosterError(primaryAttempt.value)
            ) {
                val signedContentId = extractSignedPosterContentId(path)
                if (signedContentId != null) {
                    val refreshedPath = resolveFreshPosterPath(signedContentId).getOrNull()
                    if (refreshedPath != null && refreshedPath != targetPath) {
                        return@either fetchArtworkBytes(refreshedPath, acceptHeader).bind()
                    }
                }
            }
            primaryAttempt.bind()
        }

    override suspend fun terminateSession(
        sessionId: String,
        reason: String,
    ): Either<MiruError, Unit> =
        either {
            val trimmedSessionId = sessionId.trim()
            ensure(
                trimmedSessionId.isNotEmpty() &&
                    trimmedSessionId.length <= MAX_SESSION_ID_LENGTH &&
                    !hasControlChars(sessionId) &&
                    '/' !in trimmedSessionId &&
                    '\\' !in trimmedSessionId &&
                    ".." !in trimmedSessionId,
            ) {
                MiruError.ValidationError(
                    message = "Invalid session identifier",
                    fieldErrors = mapOf("sessionId" to "must be 1..$MAX_SESSION_ID_LENGTH safe characters"),
                )
            }
            val trimmedReason = reason.trim()
            ensure(trimmedReason.length <= MAX_TERMINATE_REASON_LENGTH && !hasControlChars(reason)) {
                MiruError.ValidationError(
                    message = "Invalid termination reason",
                    fieldErrors = mapOf("reason" to "must be at most $MAX_TERMINATE_REASON_LENGTH characters without control characters"),
                )
            }

            val encodedId = URLEncoder.encode(trimmedSessionId, StandardCharsets.UTF_8)
            val url = "$baseUrl/api/v2/admin/sessions/$encodedId/terminate"
            executeRequest(
                method = HttpMethod.Post,
                url = url,
                operation = "terminate session",
                notFoundResource = "Session",
                notFoundId = trimmedSessionId,
            ) {
                contentType(ContentType.Application.Json)
                setBody(SiloTerminateSessionRequestDto(reason = trimmedReason.takeIf { it.isNotEmpty() }))
            }.map {}.bind()
        }

    override suspend fun probePlaybackHistoryAvailability(): Either<MiruError, Unit> =
        either {
            fetchPlaybackHistoryCapabilities().fold(
                ifLeft = { error ->
                    // Older Silo versions may not expose /capabilities; only fail fast on auth/reachability errors.
                    if (error !is MiruError.NotFound) {
                        raise(error)
                    }
                },
                ifRight = { caps ->
                    ensure(caps.available) {
                        MiruError.Conflict(
                            "Silo reports that watch history export is not available on this server.",
                        )
                    }
                },
            )
        }

    override suspend fun fetchPlaybackHistory(
        cursor: String?,
        pageSize: Int,
        sinceMs: Long?,
        excludedSectionKeys: Set<String>,
        allowedExternalUserIds: Set<String>?,
    ): Either<MiruError, MediaServerHistoryPage> =
        either {
            ensure(pageSize > 0) {
                MiruError.ValidationError(
                    message = "Invalid history page size",
                    fieldErrors = mapOf("pageSize" to "must be greater than 0"),
                )
            }
            val rawCursor = parseHistoryCursor(cursor).bind()
            val limit = pageSize.coerceAtMost(SILO_MAX_PAGE_LIMIT)
            val normalizedExcluded =
                excludedSectionKeys
                    .mapNotNull { it.trim().takeIf(String::isNotEmpty) }
                    .toSet()

            val collection =
                executeJsonGet<SiloPlaybackHistoryCollectionDto>(
                    url = "$baseUrl/api/v2/admin/playback-history",
                    operation = "fetch playback history",
                    notFoundResource = "Silo playback history",
                ) {
                    parameter("limit", limit)
                    if (rawCursor != null) {
                        parameter("cursor", rawCursor)
                    }
                    if (sinceMs != null) {
                        parameter("ended_after", Instant.ofEpochMilli(sinceMs).toString())
                    }
                }.mapLeft(::mapPlaybackHistoryError).bind()

            val rawNextCursor =
                collection.page
                    ?.takeIf { it.hasMore }
                    ?.nextCursor
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() && it != rawCursor }

            SiloMapper.mapPlaybackHistoryPage(
                collection = collection,
                excludedSectionKeys = normalizedExcluded,
                sinceMs = sinceMs,
                nextCursor = rawNextCursor?.let { "$HISTORY_CURSOR_PREFIX$it" },
            )
        }

    suspend fun fetchPlaybackHistoryCapabilities(): Either<MiruError, SiloPlaybackHistoryCapabilitiesDto> =
        executeJsonGet<SiloPlaybackHistoryCapabilitiesDto>(
            url = "$baseUrl/api/v2/admin/playback-history/capabilities",
            operation = "fetch playback history capabilities",
            notFoundResource = "Silo playback history capabilities",
        ).mapLeft(::mapPlaybackHistoryError)

    private fun parseHistoryCursor(cursor: String?): Either<MiruError.ValidationError, String?> =
        either {
            val trimmed = cursor?.trim()?.takeIf { it.isNotEmpty() } ?: return@either null
            ensure(
                trimmed.startsWith(HISTORY_CURSOR_PREFIX) &&
                    trimmed.length <= MAX_HISTORY_CURSOR_LENGTH &&
                    !hasControlChars(trimmed),
            ) {
                invalidHistoryCursorError()
            }
            val rawToken = trimmed.removePrefix(HISTORY_CURSOR_PREFIX).trim()
            ensure(rawToken.isNotEmpty()) { invalidHistoryCursorError() }
            rawToken
        }

    private fun invalidHistoryCursorError(): MiruError.ValidationError =
        MiruError.ValidationError(
            message = "Invalid history pagination cursor",
            fieldErrors = mapOf("cursor" to "must be an opaque Silo history cursor token"),
        )

    private fun mapPlaybackHistoryError(error: MiruError): MiruError =
        if (error is MiruError.UpstreamAuthError && error.message.contains("403")) {
            MiruError.UpstreamAuthError(
                provider = PROVIDER_NAME,
                message =
                    "Silo denied access to watch history (HTTP 403): the API key lacks the 'admin:monitor:read' " +
                        "scope or is profile-bound. Update the API key in Silo and reconnect this server.",
            )
        } else {
            error
        }

    override fun onTimelineEvent(event: MediaServerEvent.TimelineEvent) {
        recordPendingChangedId(event)
    }

    override fun events(): Flow<MediaServerEvent> = eventSource

    private suspend fun fetchLibrarySectionsFromInsights(): Either<MiruError, List<LibrarySectionInfo>> =
        either {
            val insights =
                executeJsonGet<SiloLibraryInsightsDto>(
                    url = "$baseUrl/api/v2/admin/insights/library",
                    operation = "fetch library insights",
                    notFoundResource = "Silo library insights",
                ).bind()
            val mapped = SiloMapper.mapLibrarySectionsFromInsights(insights)
            mapped.map { section ->
                section.count?.let { count -> putInsightTitleCount(section.sectionKey, count) }
                if (section.type != LibrarySectionType.OTHER) {
                    putResolvedSectionType(section.sectionKey, section.type)
                    section
                } else {
                    val resolvedType = resolveSectionTypeFromCatalog(section.sectionKey)
                    if (resolvedType != LibrarySectionType.OTHER) {
                        section.copy(type = resolvedType)
                    } else {
                        section
                    }
                }
            }
        }

    private suspend fun resolveSectionTypeFromCatalog(sectionKey: String): LibrarySectionType {
        resolvedSectionTypeById.get(sectionKey)?.let { return it }
        val sampleType =
            fetchAdminCatalogPage(
                sectionKey = sectionKey,
                siloType = null,
                limit = 1,
                cursor = null,
                includePeople = false,
            ).getOrNull()
                ?.items
                ?.firstOrNull()
                ?.type
        val inferred = SiloMapper.inferSectionTypeFromItemType(sampleType)
        if (inferred != LibrarySectionType.OTHER) {
            putResolvedSectionType(sectionKey, inferred)
        }
        return inferred
    }

    private fun putResolvedSectionType(
        sectionKey: String,
        type: LibrarySectionType,
    ) {
        resolvedSectionTypeById.put(sectionKey, type)
    }

    private fun putInsightTitleCount(
        sectionKey: String,
        count: Int,
    ) {
        insightTitleCountBySection.put(sectionKey, count)
    }

    private suspend fun fetchUsersWithProfiles(): Either<MiruError, UsersWithProfiles> =
        either {
            val users = mutableListOf<SiloAdminUserDto>()
            var cursor: String? = null
            var pages = 0
            while (pages < MAX_CURSOR_PAGES) {
                pages++
                val page =
                    executeJsonGet<SiloUserCollectionDto>(
                        url = "$baseUrl/api/v2/admin/users",
                        operation = "fetch users",
                        notFoundResource = "Silo users",
                    ) {
                        parameter("limit", SILO_MAX_PAGE_LIMIT)
                        if (cursor != null) {
                            parameter("cursor", cursor)
                        }
                    }.bind()
                users += page.items
                val nextCursor = page.page?.nextCursor?.trim()?.takeIf { it.isNotEmpty() }
                if (page.page?.hasMore != true || nextCursor == null || nextCursor == cursor) {
                    break
                }
                cursor = nextCursor
            }

            val profilesByUserId = linkedMapOf<String, List<SiloAccountProfileDto>>()
            val failedProfileAccountIds = linkedSetOf<String>()
            for (user in users) {
                if (!user.enabled) continue
                val accountId = user.id.trim().takeIf { it.isNotEmpty() } ?: continue
                fetchAccountProfiles(accountId).fold(
                    ifLeft = { err ->
                        if (err !is MiruError.NotFound) {
                            failedProfileAccountIds += accountId
                        }
                        logger.debug(
                            "Unable to fetch Silo profiles for account {}: {}",
                            accountId,
                            sanitizeMessage(err.message),
                        )
                    },
                    ifRight = { profiles ->
                        if (profiles.isNotEmpty()) {
                            profilesByUserId[accountId] = profiles
                        }
                    },
                )
            }
            UsersWithProfiles(
                users = users,
                profilesByUserId = profilesByUserId,
                failedProfileAccountIds = failedProfileAccountIds,
            )
        }

    private suspend fun fetchAccountProfiles(accountId: String): Either<MiruError, List<SiloAccountProfileDto>> =
        either {
            val encodedId = URLEncoder.encode(accountId, StandardCharsets.UTF_8)
            val all = mutableListOf<SiloAccountProfileDto>()
            var cursor: String? = null
            var pages = 0
            while (pages < MAX_CURSOR_PAGES) {
                pages++
                val page =
                    executeJsonGet<SiloProfileCollectionDto>(
                        url = "$baseUrl/api/v2/admin/users/$encodedId/profiles",
                        operation = "fetch user profiles",
                        notFoundResource = "User profiles",
                        notFoundId = accountId,
                    ) {
                        parameter("limit", SILO_MAX_PAGE_LIMIT)
                        if (cursor != null) {
                            parameter("cursor", cursor)
                        }
                    }.bind()
                all += page.items
                val nextCursor = page.page?.nextCursor?.trim()?.takeIf { it.isNotEmpty() }
                if (page.page?.hasMore != true || nextCursor == null || nextCursor == cursor) {
                    break
                }
                cursor = nextCursor
            }
            all
        }

    private suspend fun forEachCatalogPage(
        sectionKey: String,
        siloType: String?,
        includePeople: Boolean,
        onPage: (List<SiloAdminCatalogItemDto>) -> Unit,
    ): Either<MiruError, Unit> =
        either {
            var cursor: String? = null
            var pages = 0
            while (pages < MAX_CURSOR_PAGES) {
                pages++
                val page =
                    fetchAdminCatalogPage(
                        sectionKey = sectionKey,
                        siloType = siloType,
                        limit = SILO_MAX_PAGE_LIMIT,
                        cursor = cursor,
                        includePeople = includePeople,
                    ).bind()
                onPage(page.items)
                val nextCursor = page.page?.nextCursor?.trim()?.takeIf { it.isNotEmpty() }
                if (page.page?.hasMore != true || nextCursor == null || nextCursor == cursor) {
                    break
                }
                cursor = nextCursor
            }
        }

    private suspend fun fetchAdminCatalogPage(
        sectionKey: String,
        siloType: String?,
        limit: Int,
        cursor: String?,
        includePeople: Boolean,
    ): Either<MiruError, SiloCatalogItemCollectionDto> =
        executeJsonGet(
            url = "$baseUrl/api/v2/admin/catalog/items",
            operation = "fetch library items",
            notFoundResource = "Library section",
            notFoundId = sectionKey,
        ) {
            parameter("library_id", sectionKey)
            parameter("limit", limit)
            if (siloType != null) {
                parameter("type", siloType)
            }
            if (includePeople) {
                parameter("include_people", true)
            }
            if (cursor != null) {
                parameter("cursor", cursor)
            }
        }

    private suspend fun fetchCatalogItemById(
        contentId: String,
        includePeople: Boolean,
    ): Either<MiruError, SiloAdminCatalogItemDto?> =
        executeJsonGet<SiloCatalogItemCollectionDto>(
            url = "$baseUrl/api/v2/admin/catalog/items",
            operation = "fetch media item",
            notFoundResource = "Media",
            notFoundId = contentId,
        ) {
            parameter("content_ids", contentId)
            parameter("limit", 1)
            if (includePeople) {
                parameter("include_people", true)
            }
        }.map { collection -> collection.items.firstOrNull { it.contentId == contentId } ?: collection.items.firstOrNull() }

    private suspend fun fetchCatalogItemsByIds(
        contentIds: List<String>,
        includePeople: Boolean,
    ): Either<MiruError, List<SiloAdminCatalogItemDto>> =
        either {
            val results = mutableListOf<SiloAdminCatalogItemDto>()
            for (chunk in contentIds.chunked(CONTENT_IDS_BATCH_SIZE)) {
                val page =
                    executeJsonGet<SiloCatalogItemCollectionDto>(
                        url = "$baseUrl/api/v2/admin/catalog/items",
                        operation = "fetch media items",
                        notFoundResource = "Media",
                    ) {
                        chunk.forEach { id -> parameter("content_ids", id) }
                        parameter("limit", chunk.size)
                        if (includePeople) {
                            parameter("include_people", true)
                        }
                    }.bind()
                results += page.items
            }
            results
        }

    private suspend fun resolveFreshPosterPath(contentId: String): Either<MiruError, String?> =
        either {
            val item = fetchCatalogItemById(contentId, includePeople = false).bind()
            val direct = sanitizeRelativePosterPath(item?.posterUrl)
            if (direct != null) return@either direct
            val seriesId =
                when {
                    item != null && SiloMapper.mapMediaType(item.type) == MediaType.EPISODE ->
                        item.seriesId?.trim()?.takeIf { it.isNotEmpty() && it != contentId }
                            ?: deriveSiloSeriesId(contentId)

                    item == null -> deriveSiloSeriesId(contentId)
                    else -> null
                }
            seriesId?.let { parentId ->
                fetchCatalogItemById(parentId, includePeople = false)
                    .bind()
                    ?.posterUrl
                    ?.let(::sanitizeRelativePosterPath)
            }
        }

    private fun sanitizeRelativePosterPath(raw: String?): String? =
        raw?.trim()?.takeIf { it.startsWith("/") && !it.startsWith("//") }

    private fun isRefreshableSignedPosterError(error: MiruError): Boolean =
        when (error) {
            is MiruError.NotFound,
            is MiruError.UpstreamAuthError,
            -> true

            is MiruError.UpstreamUnavailable ->
                error.httpStatusCode == HttpStatusCode.Gone.value || error.message.contains("HTTP 410")
            else -> false
        }

    private suspend fun fetchArtworkBytes(
        path: String,
        acceptHeader: String,
        redirectDepth: Int = 0,
    ): Either<MiruError, ArtworkData> {
        val url =
            requireAllowedHttpOrigin("$baseUrl$path", allowedOrigins).fold(
                ifLeft = {
                    return MiruError
                        .ValidationError(
                            message = "Artwork URL target is outside the configured Silo origin",
                            fieldErrors = mapOf("path" to "must stay on the configured server origin"),
                        ).left()
                },
                ifRight = { it },
            )

        var rateLimitAttempt = 0
        var busyAttempt = 0
        while (true) {
            val outcome =
                sharedHttp
                    .executeStreamingRaw(
                        url = url,
                        method = HttpMethod.Get,
                        operation = "fetch artwork",
                        notFoundResource = "Artwork",
                        notFoundId = path,
                        onResponse = { response ->
                            Either.Right(
                                classifyArtworkResponse(
                                    response = response,
                                    path = path,
                                    redirectDepth = redirectDepth,
                                    rateLimitAttempt = rateLimitAttempt,
                                    busyAttempt = busyAttempt,
                                ),
                            )
                        },
                    ) {
                        header(HttpHeaders.Accept, acceptHeader)
                    }.fold(
                        ifLeft = { err -> ArtworkAttemptOutcome.Done(err.left()) },
                        ifRight = { it },
                    )

            when (outcome) {
                is ArtworkAttemptOutcome.Done -> return outcome.result
                is ArtworkAttemptOutcome.Redirect ->
                    return fetchArtworkBytes(
                        path = outcome.location,
                        acceptHeader = acceptHeader,
                        redirectDepth = redirectDepth + 1,
                    )

                is ArtworkAttemptOutcome.RetryAfter -> {
                    if (outcome.recordGlobalCooldown) {
                        sharedHttp.recordRateLimitCooldown(outcome.delayMs)
                        rateLimitAttempt++
                        logger.debug(
                            "Silo rate-limited fetch artwork (HTTP 429); retrying attempt {}/{} after {}ms",
                            rateLimitAttempt,
                            MAX_RATE_LIMIT_RETRIES,
                            outcome.delayMs,
                        )
                    } else {
                        busyAttempt++
                        logger.debug(
                            "Silo artwork fetch busy (HTTP 503); retrying attempt {}/{} after {}ms",
                            busyAttempt,
                            MAX_ARTWORK_BUSY_RETRIES,
                            outcome.delayMs,
                        )
                    }
                    sleepMs(outcome.delayMs)
                }
            }
        }
    }

    private suspend fun classifyArtworkResponse(
        response: HttpResponse,
        path: String,
        redirectDepth: Int,
        rateLimitAttempt: Int,
        busyAttempt: Int,
    ): ArtworkAttemptOutcome {
        if (response.status == HttpStatusCode.TooManyRequests && rateLimitAttempt < MAX_RATE_LIMIT_RETRIES) {
            val delayMs = sharedHttp.computeRateLimitDelayMs(response.headers[HttpHeaders.RetryAfter], rateLimitAttempt)
            Either.catch { response.bodyAsText() }.fold(ifLeft = {}, ifRight = {})
            return ArtworkAttemptOutcome.RetryAfter(delayMs = delayMs, recordGlobalCooldown = true)
        }
        val busyRetryAfterSeconds =
            if (response.status == HttpStatusCode.ServiceUnavailable &&
                path.startsWith(ITEM_POSTERS_PREFIX) &&
                busyAttempt < MAX_ARTWORK_BUSY_RETRIES
            ) {
                response.headers[HttpHeaders.RetryAfter]
                    ?.trim()
                    ?.toLongOrNull()
                    ?.takeIf { it in 1L..MAX_ARTWORK_BUSY_RETRY_AFTER_SECONDS }
            } else {
                null
            }
        if (busyRetryAfterSeconds != null) {
            val delayMs = (busyRetryAfterSeconds * MILLIS_PER_SECOND).coerceIn(RATE_LIMIT_MIN_DELAY_MS, ARTWORK_BUSY_MAX_DELAY_MS)
            Either.catch { response.bodyAsText() }.fold(ifLeft = {}, ifRight = {})
            return ArtworkAttemptOutcome.RetryAfter(delayMs = delayMs, recordGlobalCooldown = false)
        }
        if (response.status in ARTWORK_REDIRECT_STATUSES && redirectDepth == 0) {
            val location = response.headers[HttpHeaders.Location]?.trim()
            if (location != null && validateArtworkPath(location).isRight()) {
                return ArtworkAttemptOutcome.Redirect(location)
            }
            return ArtworkAttemptOutcome.Done(
                MiruError
                    .UpstreamUnavailable(
                        provider = PROVIDER_NAME,
                        message = "Silo returned an unsafe artwork redirect location",
                    ).left(),
            )
        }
        if (!response.status.isSuccess()) {
            return ArtworkAttemptOutcome.Done(
                sharedHttp.mapStatusError(response.status, "fetch artwork", "Artwork", path).left(),
            )
        }
        val data =
            either {
                val bytes =
                    readBoundedArtworkBytes(
                        response = response,
                        provider = PROVIDER_NAME,
                        sanitizeMessage = ::sanitizeMessage,
                    ).bind()
                val contentType =
                    response.contentType()?.withoutParameters()?.toString() ?: DEFAULT_ARTWORK_CONTENT_TYPE
                ArtworkData(bytes = bytes, contentType = contentType)
            }
        return ArtworkAttemptOutcome.Done(data)
    }

    private fun recordPendingChangedId(event: MediaServerEvent.TimelineEvent) {
        val sectionId = event.sectionId?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val itemId = event.itemId.trim().takeIf { it.isNotEmpty() && it != sectionId } ?: return
        if (event.metadataState.equals("deleted", ignoreCase = true)) return
        val bucket = pendingChangedIdsBySection.computeIfAbsent(sectionId) { ConcurrentHashMap.newKeySet() }
        if (bucket.size < MAX_PENDING_CHANGED_IDS_PER_SECTION) {
            bucket += itemId
        }
    }

    private fun drainPendingChangedIds(sectionKey: String): List<String> {
        val bucket = pendingChangedIdsBySection.remove(sectionKey) ?: return emptyList()
        return bucket.toList()
    }

    private suspend inline fun <reified T> executeJsonGet(
        url: String,
        operation: String,
        notFoundResource: String,
        notFoundId: String? = null,
        noinline configure: HttpRequestBuilder.() -> Unit = {},
    ): Either<MiruError, T> =
        sharedHttp.executeJson(
            url = url,
            method = HttpMethod.Get,
            operation = operation,
            notFoundResource = notFoundResource,
            notFoundId = notFoundId,
        ) {
            header(HttpHeaders.Accept, ContentType.Application.Json.toString())
            configure()
        }

    private suspend fun executeRequest(
        method: HttpMethod,
        url: String,
        operation: String,
        notFoundResource: String,
        notFoundId: String? = null,
        configure: HttpRequestBuilder.() -> Unit = {},
    ): Either<MiruError, HttpResponse> =
        sharedHttp.executeRequest(
            url = url,
            method = method,
            operation = operation,
            notFoundResource = notFoundResource,
            notFoundId = notFoundId,
        ) {
            header(HttpHeaders.Accept, ContentType.Application.Json.toString())
            configure()
        }

    private fun putEpisodeCountSnapshot(
        sectionKey: String,
        episodeCount: Int,
    ) {
        episodeCountCache.put(sectionKey, episodeCount)
    }

    private fun consumeFreshEpisodeCount(sectionKey: String): Int? = episodeCountCache.remove(sectionKey)

    private fun putCursorCheckpoint(
        key: CursorCacheKey,
        checkpoint: CursorCheckpoint,
    ) {
        catalogCursors.put(key, checkpoint)
    }

    private fun isUnsupportedCatalogType(itemType: LibraryItemType?): Boolean =
        itemType in UNSUPPORTED_CATALOG_TYPES

    private fun mapSiloCatalogType(itemType: LibraryItemType?): String? =
        when (itemType) {
            LibraryItemType.MOVIE -> SILO_TYPE_MOVIE
            LibraryItemType.SHOW -> SILO_TYPE_SERIES
            LibraryItemType.EPISODE -> SILO_TYPE_EPISODE
            else -> null
        }

    private fun extractUnsignedPosterContentId(path: String): String? {
        if (!path.startsWith(ITEM_POSTERS_PREFIX)) return null
        val remainder = path.removePrefix(ITEM_POSTERS_PREFIX)
        val query = remainder.substringAfter('?', missingDelimiterValue = "")
        if (query.contains("sig=")) return null
        val rawId = remainder.substringBefore('?').trim()
        val decoded = Either.catch { URLDecoder.decode(rawId, StandardCharsets.UTF_8) }.getOrNull()?.trim() ?: return null
        return decoded.takeIf { it.isNotEmpty() && '/' !in it }
    }

    private fun extractSignedPosterContentId(path: String): String? {
        if (!path.startsWith(ITEM_POSTERS_PREFIX)) return null
        val remainder = path.removePrefix(ITEM_POSTERS_PREFIX)
        val rawId = remainder.substringBefore('?').trim()
        val decoded = Either.catch { URLDecoder.decode(rawId, StandardCharsets.UTF_8) }.getOrNull()?.trim() ?: return null
        return decoded.takeIf { it.isNotEmpty() && '/' !in it }
    }

    private fun validateId(
        id: String,
        fieldName: String,
    ): Either<MiruError.ValidationError, String> =
        either {
            val trimmed = id.trim()
            ensure(
                trimmed.isNotEmpty() &&
                    !hasControlChars(id) &&
                    '/' !in trimmed &&
                    '\\' !in trimmed &&
                    ".." !in trimmed,
            ) {
                MiruError.ValidationError(
                    message = "Invalid $fieldName",
                    fieldErrors = mapOf(fieldName to "must be a non-empty identifier without path separators"),
                )
            }
            trimmed
        }

    private fun validateArtworkParams(
        path: String,
        width: Int?,
        height: Int?,
    ): Either<MiruError.ValidationError, Unit> =
        either {
            validateArtworkPath(path).map {}.bind()
            if (width != null) {
                ensure(width in 1..MAX_ARTWORK_DIMENSION) {
                    MiruError.ValidationError(
                        message = "Invalid artwork width",
                        fieldErrors = mapOf("width" to "must be between 1 and $MAX_ARTWORK_DIMENSION"),
                    )
                }
            }
            if (height != null) {
                ensure(height in 1..MAX_ARTWORK_DIMENSION) {
                    MiruError.ValidationError(
                        message = "Invalid artwork height",
                        fieldErrors = mapOf("height" to "must be between 1 and $MAX_ARTWORK_DIMENSION"),
                    )
                }
            }
        }

    private fun validateArtworkPath(path: String): Either<MiruError.ValidationError, String> =
        either {
            val trimmed = path.trim()
            val lower = trimmed.lowercase(Locale.ROOT)
            val invalid =
                trimmed.isEmpty() ||
                    !trimmed.startsWith("/") ||
                    trimmed.startsWith("//") ||
                    '\\' in trimmed ||
                    hasControlChars(trimmed) ||
                    ".." in lower ||
                    "%2e" in lower ||
                    "%2f" in lower ||
                    "%5c" in lower
            ensure(!invalid) {
                MiruError.ValidationError(
                    message = "Invalid artwork path",
                    fieldErrors = mapOf("path" to "must be a safe relative path starting with '/'"),
                )
            }
            trimmed
        }

    private fun hasControlChars(value: String): Boolean =
        value.any { ch -> ch.code < ASCII_SPACE || ch.code == ASCII_DEL }

    private fun sanitizeMessage(raw: String?): String = redactSiloSecrets(raw, config.apiKey)

    companion object {
        const val PROVIDER_NAME = "silo"
        private const val SILO_TYPE_MOVIE = "movie"
        private const val SILO_TYPE_SERIES = "series"
        private const val SILO_TYPE_EPISODE = "episode"
        private val UNSUPPORTED_CATALOG_TYPES =
            setOf(
                LibraryItemType.ARTIST,
                LibraryItemType.ALBUM,
                LibraryItemType.TRACK,
                LibraryItemType.SEASON,
            )
    }
}
