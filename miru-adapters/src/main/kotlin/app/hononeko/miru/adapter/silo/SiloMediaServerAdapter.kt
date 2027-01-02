package app.hononeko.miru.adapter.silo

import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.ArtworkFetchOptions
import app.hononeko.miru.adapter.HistoryExportCapability
import app.hononeko.miru.adapter.LibraryCatalogCapability
import app.hononeko.miru.adapter.LibraryCursorPage
import app.hononeko.miru.adapter.LibraryItemInfo
import app.hononeko.miru.adapter.LibraryItemType
import app.hononeko.miru.adapter.LibraryItemsPage
import app.hononeko.miru.adapter.LibrarySectionCounts
import app.hononeko.miru.adapter.LibrarySectionInfo
import app.hononeko.miru.adapter.LibrarySectionType
import app.hononeko.miru.adapter.MediaDetailsCapability
import app.hononeko.miru.adapter.MediaIssuesCapability
import app.hononeko.miru.adapter.MediaItemDetails
import app.hononeko.miru.adapter.MediaRequestsCapability
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.MediaServerEvent
import app.hononeko.miru.adapter.MediaServerHistoryPage
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.MediaUser
import app.hononeko.miru.adapter.MediaUserLibraryAccess
import app.hononeko.miru.adapter.MediaUserRoster
import app.hononeko.miru.adapter.RealtimeEventSource
import app.hononeko.miru.adapter.ServerCompanionPluginCapability
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.adapter.ServerWebhookAutoConfigCapability
import app.hononeko.miru.adapter.SessionControlCapability
import app.hononeko.miru.adapter.UserRosterCapability
import app.hononeko.miru.adapter.http.DEFAULT_MEDIA_SERVER_CONNECT_TIMEOUT_MS
import app.hononeko.miru.adapter.http.DEFAULT_MEDIA_SERVER_REQUEST_TIMEOUT_MS
import app.hononeko.miru.adapter.http.ForbiddenErrorPolicy
import app.hononeko.miru.adapter.http.MediaServerHttpClient
import app.hononeko.miru.adapter.http.ServerOrigin
import app.hononeko.miru.adapter.http.createMediaServerRestHttpClient
import app.hononeko.miru.adapter.http.readBoundedArtworkBytes
import app.hononeko.miru.adapter.http.requireAllowedHttpOrigin
import app.hononeko.miru.canonical.CanonicalSourceRef
import app.hononeko.miru.domain.BoundedTtlCache
import app.hononeko.miru.domain.deriveSiloSeriesId
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamAuthReason
import app.hononeko.miru.issues.CanonicalIssueProvider
import app.hononeko.miru.requests.CanonicalRequestProvider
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
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.slf4j.LoggerFactory
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

private const val SILO_MAX_PAGE_LIMIT = 200
private const val MAX_CURSOR_PAGES = 500
private const val MAX_PENDING_CHANGED_SECTIONS = 64
private const val MAX_SECTION_CACHE_ENTRIES = 256
private const val MAX_PENDING_CHANGED_IDS_PER_SECTION = 200
private const val CONTENT_IDS_BATCH_SIZE = 50
internal const val MAX_CONCURRENT_PROFILE_FETCHES = 8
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
private const val CATALOG_CURSOR_PREFIX = "silo:v1:"
private const val ARTWORK_ACCEPT_HEADER = "image/jpeg, image/png, image/webp, image/*;q=0.8"
private const val ARTWORK_WEBP_ACCEPT_HEADER = "image/webp, image/jpeg, image/png, image/*;q=0.8"
private const val DEFAULT_ARTWORK_CONTENT_TYPE = "image/jpeg"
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
    clockMs: () -> Long = System::currentTimeMillis,
    sleepMs: suspend (Long) -> Unit = { delay(it) },
) : MediaServerAdapter,
    LibraryCatalogCapability,
    UserRosterCapability,
    SessionControlCapability,
    MediaDetailsCapability,
    HistoryExportCapability,
    RealtimeEventSource,
    MediaRequestsCapability,
    MediaIssuesCapability {
    override val serverType: String = PROVIDER_NAME
    override val declaredCapabilities: MediaServerCapabilities = SiloMediaServerProvider.CAPABILITIES

    override fun bindMediaRequests(source: CanonicalSourceRef): CanonicalRequestProvider =
        SiloMediaRequestsAdapter(
            source = source,
            baseUrl = baseUrl,
            sharedHttp = sharedHttp,
            keyScopeState = keyScopeState,
        )

    override fun bindMediaIssues(source: CanonicalSourceRef): CanonicalIssueProvider =
        SiloMediaIssuesAdapter(
            source = source,
            baseUrl = baseUrl,
            sharedHttp = sharedHttp,
            keyScopeState = keyScopeState,
        )

    override val webhookAutoConfig: ServerWebhookAutoConfigCapability
        get() = SiloServerWebhookClient(baseUrl = baseUrl, sharedHttp = sharedHttp)

    override val companionPlugin: ServerCompanionPluginCapability
        get() = SiloCompanionPluginClient(baseUrl = baseUrl, sharedHttp = sharedHttp)

    private val logger = LoggerFactory.getLogger(SiloMediaServerAdapter::class.java)
    private val baseUrl: String = config.baseUrl.trimEnd('/')
    private val allowedOrigins: Set<ServerOrigin> = siloAllowedRestOrigins(baseUrl)
    private val authHeaderValue: String = "Bearer ${config.apiKey}"

    private data class UserRosterStreamSummary(
        val complete: Boolean,
    )

    private sealed interface ArtworkAttemptOutcome {
        data class Done(
            val result: Either<MiruError, ArtworkData>,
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
            maxEntries = MAX_PENDING_CHANGED_SECTIONS,
            clock = clockMs,
        )
    private val keyScopeState = SiloKeyScopeState(clockMs = clockMs)
    private val userRosterCache = SiloUserRosterCache(clockMs = clockMs)
    private val signedPosterCache = SiloSignedPosterCache(clockMs = clockMs)

    /** Releases cached roster, signed artwork, and key-scope state held by this adapter instance. */
    fun close() {
        userRosterCache.clear()
        signedPosterCache.clear()
        keyScopeState.clear()
    }

    internal fun signedPosterCacheSize(): Int = signedPosterCache.size()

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
            val posterCacheGen = signedPosterCache.currentGeneration()
            val snapshots = mutableListOf<ActiveStreamSnapshot>()
            forEachCursorPage(
                itemsOf = SiloSessionCollectionDto::items,
                pageInfoOf = SiloSessionCollectionDto::page,
                fetchPage = { cursor ->
                    executeJsonGet<SiloSessionCollectionDto>(
                        url = "$baseUrl/api/v2/admin/sessions",
                        operation = "fetch active sessions",
                        notFoundResource = "Silo sessions",
                    ) {
                        parameter("limit", SILO_MAX_PAGE_LIMIT)
                        if (cursor != null) parameter("cursor", cursor)
                    }
                },
            ) { pageItems ->
                for (dto in pageItems) {
                    SiloMapper.mapSession(dto)?.let { snapshot ->
                        signedPosterCache.putIfSafe(snapshot.media.ratingKey, snapshot.media.thumbPath, posterCacheGen)
                        snapshots += snapshot
                    }
                }
            }.bind()
            snapshots
        }

    override suspend fun fetchUsers(): Either<MiruError, List<MediaUser>> =
        userRosterCache.getOrFetch(::fetchUserRosterSnapshot).map { it.users }

    override suspend fun fetchUserRoster(): Either<MiruError, MediaUserRoster> =
        userRosterCache.getOrFetch(::fetchUserRosterSnapshot).map { snapshot ->
            MediaUserRoster(users = snapshot.users, complete = snapshot.complete)
        }

    override suspend fun fetchUserLibraryAccess(): Either<MiruError, List<MediaUserLibraryAccess>> =
        userRosterCache.getOrFetch(::fetchUserRosterSnapshot).map { it.libraryAccess }

    override suspend fun fetchLibrarySections(): Either<MiruError, List<LibrarySectionInfo>> =
        either {
            val sections =
                if (keyScopeState.isDenied(SiloScopeCapability.LIBRARIES_READ)) {
                    fetchLibrarySectionsFromInsights().bind()
                } else {
                    val scopeGen = keyScopeState.currentGeneration()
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
                            if (err.isSiloForbiddenScopeError()) {
                                keyScopeState.recordIfGeneration(scopeGen, SiloScopeCapability.LIBRARIES_READ, allowed = false)
                                fetchLibrarySectionsFromInsights().bind()
                            } else {
                                raise(err)
                            }
                        },
                        ifRight = {
                            keyScopeState.recordIfGeneration(scopeGen, SiloScopeCapability.LIBRARIES_READ, allowed = true)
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

                LibraryItemType.SEASON -> countSeasonsAndEpisodes(sectionKey).bind().first

                LibraryItemType.EPISODE -> countSeasonsAndEpisodes(sectionKey).bind().second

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

    override suspend fun fetchSectionCounts(section: LibrarySectionInfo): Either<MiruError, LibrarySectionCounts> =
        either {
            val normalizedSectionKey = validateId(section.sectionKey, "sectionKey").bind()
            when (section.type) {
                LibrarySectionType.ARTIST ->
                    LibrarySectionCounts(
                        itemCount = 0,
                        childCount = 0,
                        leafCount = insightTitleCountBySection.get(normalizedSectionKey) ?: 0,
                    )

                LibrarySectionType.SHOW -> {
                    val shows = fetchLibraryCount(section.sectionKey, itemType = LibraryItemType.SHOW).bind()
                    val (seasons, episodes) = countSeasonsAndEpisodes(section.sectionKey).bind()
                    LibrarySectionCounts(itemCount = shows, childCount = seasons, leafCount = episodes)
                }

                LibrarySectionType.MOVIE -> {
                    val movies = fetchLibraryCount(section.sectionKey, itemType = LibraryItemType.MOVIE).bind()
                    LibrarySectionCounts(itemCount = movies, childCount = 0, leafCount = movies)
                }

                LibrarySectionType.PHOTO,
                LibrarySectionType.OTHER,
                -> {
                    val count = fetchLibraryCount(section.sectionKey).bind()
                    LibrarySectionCounts(itemCount = count, childCount = 0, leafCount = count)
                }
            }
        }

    private suspend fun countSeasonsAndEpisodes(sectionKey: String): Either<MiruError, Pair<Int, Int>> =
        either {
            val seasonsBySeries = HashMap<String, HashSet<Int>>()
            var seasonCount = 0
            var totalEpisodes = 0
            forEachCatalogPage(sectionKey = sectionKey, siloType = SILO_TYPE_EPISODE, includePeople = false) { items ->
                totalEpisodes += items.size
                for (item in items) {
                    val seriesId = item.seriesId?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                    val seasonNum = item.seasonNumber ?: continue
                    if (seasonsBySeries.getOrPut(seriesId) { HashSet() }.add(seasonNum)) {
                        seasonCount++
                    }
                }
            }.bind()
            seasonCount to totalEpisodes
        }

    private fun validateCatalogPagination(
        sectionKey: String,
        size: Int,
        start: Int = 0,
    ): Either<MiruError.ValidationError, Unit> =
        either {
            validateId(sectionKey, "sectionKey").map {}.bind()
            ensure(start >= 0) {
                MiruError.ValidationError("Invalid pagination offset", mapOf("start" to "must be greater than or equal to 0"))
            }
            ensure(size > 0) {
                MiruError.ValidationError("Invalid pagination size", mapOf("size" to "must be greater than 0"))
            }
        }

    override suspend fun fetchLibraryItemsPage(
        sectionKey: String,
        cursor: String?,
        size: Int,
        itemType: LibraryItemType?,
    ): Either<MiruError, LibraryCursorPage> =
        either {
            validateCatalogPagination(sectionKey, size).bind()
            val rawCursor = parseCatalogCursor(cursor).bind()
            if (isUnsupportedCatalogType(itemType)) return@either LibraryCursorPage(emptyList(), nextCursor = null, totalSize = null)
            val siloType = mapSiloCatalogType(itemType)
            val limit = size.coerceAtMost(SILO_MAX_PAGE_LIMIT)
            val posterCacheGen = signedPosterCache.currentGeneration()
            val page = fetchAdminCatalogPage(sectionKey, siloType, limit, rawCursor, siloType != SILO_TYPE_EPISODE).bind()
            val mapped = page.items.mapNotNull { SiloMapper.mapLibraryItem(sectionKey, it) }
            val rawNextCursor =
                page.page
                    ?.takeIf { it.hasMore && page.items.isNotEmpty() }
                    ?.nextCursor
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
            if (rawNextCursor != null && rawNextCursor == rawCursor) {
                raise(MiruError.UpstreamUnavailable(PROVIDER_NAME, "Silo catalog pagination returned a repeated cursor"))
            }
            mapped.forEach { signedPosterCache.putIfSafe(it.ratingKey, it.thumbPath, posterCacheGen) }
            LibraryCursorPage(mapped, rawNextCursor?.let { "$CATALOG_CURSOR_PREFIX$it" }, totalSize = null)
        }

    override suspend fun fetchRecentLibraryItemsPage(
        sectionKey: String,
        cursor: String?,
        size: Int,
        itemType: LibraryItemType?,
    ): Either<MiruError, LibraryCursorPage> =
        either {
            validateCatalogPagination(sectionKey, size).bind()
            val rawCursor = parseCatalogCursor(cursor).bind()
            if (isUnsupportedCatalogType(itemType)) return@either LibraryCursorPage(emptyList(), nextCursor = null, totalSize = null)
            if (rawCursor != null) return@either fetchLibraryItemsPage(sectionKey, cursor, size, itemType).bind()
            val changedIds = drainPendingChangedIds(sectionKey)
            if (changedIds.isEmpty()) return@either fetchLibraryItemsPage(sectionKey, null, size, itemType).bind()
            val siloType = mapSiloCatalogType(itemType)
            val posterCacheGen = signedPosterCache.currentGeneration()
            val changedItems =
                fetchCatalogItemsByIds(changedIds, includePeople = siloType != SILO_TYPE_EPISODE)
                    .getOrNull()
                    .orEmpty()
                    .filter { dto -> siloType == null || dto.type.trim().equals(siloType, ignoreCase = true) }
                    .mapNotNull { dto -> SiloMapper.mapLibraryItem(sectionKey, dto) }
            changedItems.forEach { signedPosterCache.putIfSafe(it.ratingKey, it.thumbPath, posterCacheGen) }
            val basePage = fetchLibraryItemsPage(sectionKey, null, size, itemType).bind()
            if (changedItems.isEmpty()) return@either basePage
            val merged = LinkedHashMap<String, LibraryItemInfo>(changedItems.size + basePage.items.size)
            changedItems.forEach { merged.putIfAbsent(it.ratingKey, it) }
            basePage.items.forEach { merged.putIfAbsent(it.ratingKey, it) }
            LibraryCursorPage(merged.values.toList(), nextCursor = basePage.nextCursor, totalSize = null)
        }

    override suspend fun fetchLibraryItems(
        sectionKey: String,
        start: Int,
        size: Int,
        itemType: LibraryItemType?,
    ): Either<MiruError, LibraryItemsPage> =
        either {
            validateCatalogPagination(sectionKey, size, start).bind()
            if (isUnsupportedCatalogType(itemType)) return@either LibraryItemsPage(0, start, emptyList())
            if (start == 0 && size <= SILO_MAX_PAGE_LIMIT) {
                val firstPage = fetchLibraryItemsPage(sectionKey, null, size, itemType).bind()
                val reportedTotal = if (firstPage.nextCursor != null) firstPage.items.size + 1 else firstPage.items.size
                return@either LibraryItemsPage(reportedTotal, 0, firstPage.items)
            }
            val siloType = mapSiloCatalogType(itemType)
            val posterCacheGen = signedPosterCache.currentGeneration()
            val collected = mutableListOf<LibraryItemInfo>()
            var seen = 0
            var hasMoreAfterSlice = false
            var cursor: String? = null
            var pages = 0
            val seenCursors = HashSet<String>()
            while (pages < MAX_CURSOR_PAGES) {
                pages++
                val page =
                    fetchAdminCatalogPage(sectionKey, siloType, SILO_MAX_PAGE_LIMIT, cursor, siloType != SILO_TYPE_EPISODE).bind()
                for (dto in page.items) {
                    val mapped = SiloMapper.mapLibraryItem(sectionKey, dto) ?: continue
                    if (seen >= start && collected.size < size) {
                        signedPosterCache.putIfSafe(mapped.ratingKey, mapped.thumbPath, posterCacheGen)
                        collected += mapped
                    }
                    seen++
                }
                val nextCursor = page.page?.nextCursor?.trim()?.takeIf { it.isNotEmpty() }
                val pageHasMore =
                    page.page?.hasMore == true &&
                        page.items.isNotEmpty() &&
                        nextCursor != null &&
                        nextCursor != cursor &&
                        seenCursors.add(nextCursor)
                if (seen >= start + size) {
                    hasMoreAfterSlice = pageHasMore || seen > start + size
                    break
                }
                if (!pageHasMore) break
                cursor = nextCursor
            }
            LibraryItemsPage(if (hasMoreAfterSlice) start + collected.size + 1 else seen, start, collected)
        }

    override suspend fun fetchRecentLibraryItems(
        sectionKey: String,
        start: Int,
        size: Int,
        itemType: LibraryItemType?,
    ): Either<MiruError, LibraryItemsPage> =
        either {
            validateCatalogPagination(sectionKey, size, start).bind()
            if (isUnsupportedCatalogType(itemType)) return@either LibraryItemsPage(0, start, emptyList())
            if (start != 0) return@either fetchLibraryItems(sectionKey, start, size, itemType).bind()
            val page = fetchRecentLibraryItemsPage(sectionKey, null, size, itemType).bind()
            LibraryItemsPage(if (page.nextCursor != null) page.items.size + 1 else page.items.size, 0, page.items)
        }

    override suspend fun fetchMediaDetails(ratingKey: String): Either<MiruError, MediaItemDetails> =
        either {
            validateId(ratingKey, "ratingKey").map {}.bind()
            val posterCacheGen = signedPosterCache.currentGeneration()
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
            val details =
                SiloMapper.mapMediaItemDetails(
                    item = item,
                    parentSeries = parentSeries,
                    librarySectionTitle = sectionTitle,
                )
            signedPosterCache.putIfSafe(details.ratingKey, details.thumbPath, posterCacheGen)
            parentSeries?.let { series ->
                signedPosterCache.putIfSafe(series.contentId.trim(), series.posterUrl, posterCacheGen)
            }
            details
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
            "$SILO_ITEM_POSTERS_PREFIX$encoded?kind=backdrop"
        } else {
            "$SILO_ITEM_POSTERS_PREFIX$encoded"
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
            val acceptHeader = if (options.preferWebp) ARTWORK_WEBP_ACCEPT_HEADER else ARTWORK_ACCEPT_HEADER
            signedPosterCache
                .fetchPoster(
                    requestedPath = path,
                    acceptHeader = acceptHeader,
                    fetchCatalogItem = { id -> fetchCatalogItemById(id, includePeople = false) },
                    fetchBytes = ::fetchArtworkBytes,
                ).bind()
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
        parseOpaqueCursor(
            cursor = cursor,
            prefix = HISTORY_CURSOR_PREFIX,
            message = "Invalid history pagination cursor",
            fieldDetail = "must be an opaque Silo history cursor token",
        )

    private fun parseCatalogCursor(cursor: String?): Either<MiruError.ValidationError, String?> =
        parseOpaqueCursor(
            cursor = cursor,
            prefix = CATALOG_CURSOR_PREFIX,
            message = "Invalid library pagination cursor",
            fieldDetail = "must be an opaque Silo library cursor token",
        )

    private fun parseOpaqueCursor(
        cursor: String?,
        prefix: String,
        message: String,
        fieldDetail: String,
    ): Either<MiruError.ValidationError, String?> =
        either {
            val trimmed = cursor?.trim()?.takeIf { it.isNotEmpty() } ?: return@either null
            ensure(
                trimmed.startsWith(prefix) &&
                    trimmed.length <= MAX_HISTORY_CURSOR_LENGTH &&
                    !hasControlChars(trimmed),
            ) {
                MiruError.ValidationError(
                    message = message,
                    fieldErrors = mapOf("cursor" to fieldDetail),
                )
            }
            val rawToken = trimmed.removePrefix(prefix).trim()
            ensure(rawToken.isNotEmpty()) {
                MiruError.ValidationError(
                    message = message,
                    fieldErrors = mapOf("cursor" to fieldDetail),
                )
            }
            rawToken
        }

    private fun mapPlaybackHistoryError(error: MiruError): MiruError =
        if (error.isSiloForbiddenScopeError()) {
            MiruError.UpstreamAuthError(
                provider = PROVIDER_NAME,
                message =
                    "Silo denied access to watch history (HTTP 403): the API key lacks the 'admin:monitor:read' " +
                        "scope or is profile-bound. Update the API key in Silo and reconnect this server.",
                reason = UpstreamAuthReason.INSUFFICIENT_SCOPE,
                httpStatusCode = HttpStatusCode.Forbidden.value,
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

    private suspend fun fetchUserRosterSnapshot(): Either<MiruError, SiloUserRosterSnapshot> =
        either {
            val users = mutableListOf<MediaUser>()
            val libraryAccess = mutableListOf<MediaUserLibraryAccess>()
            val summary =
                streamUsersWithProfiles { pageUsers, profilesByUserId, failedAccountIds ->
                    users +=
                        SiloMapper.mapUsersAndProfiles(
                            users = pageUsers,
                            profilesByUserId = profilesByUserId,
                            skippedAccountIds = failedAccountIds,
                        )
                    libraryAccess +=
                        SiloMapper.mapUserLibraryAccess(
                            users = pageUsers,
                            profilesByUserId = profilesByUserId,
                            skippedAccountIds = failedAccountIds,
                        )
                }.bind()
            SiloUserRosterSnapshot(users = users, libraryAccess = libraryAccess, complete = summary.complete)
        }

    private suspend fun streamUsersWithProfiles(
        onPage: (
            users: List<SiloAdminUserDto>,
            profilesByUserId: Map<String, List<SiloAccountProfileDto>>,
            failedAccountIds: Set<String>,
        ) -> Unit,
    ): Either<MiruError, UserRosterStreamSummary> =
        either {
            val semaphore = Semaphore(MAX_CONCURRENT_PROFILE_FETCHES)
            var enabledAccountCount = 0
            var failedProfileCount = 0
            var firstProfileError: MiruError? = null

            forEachCursorPage(
                itemsOf = SiloUserCollectionDto::items,
                pageInfoOf = SiloUserCollectionDto::page,
                fetchPage = { cursor ->
                    executeJsonGet<SiloUserCollectionDto>(
                        url = "$baseUrl/api/v2/admin/users",
                        operation = "fetch users",
                        notFoundResource = "Silo users",
                    ) {
                        parameter("limit", SILO_MAX_PAGE_LIMIT)
                        if (cursor != null) parameter("cursor", cursor)
                    }
                },
            ) { pageUsers ->
                val enabledAccountIds =
                    pageUsers
                        .mapNotNull { user ->
                            if (!user.enabled) null else user.id.trim().takeIf { it.isNotEmpty() }
                        }.distinct()
                enabledAccountCount += enabledAccountIds.size

                val pageProfilesByUserId = linkedMapOf<String, List<SiloAccountProfileDto>>()
                val pageFailedAccountIds = linkedSetOf<String>()
                if (enabledAccountIds.isNotEmpty()) {
                    val profileResults =
                        coroutineScope {
                            enabledAccountIds.map { accountId ->
                                async {
                                    semaphore.withPermit {
                                        accountId to fetchAccountProfiles(accountId)
                                    }
                                }
                            }.awaitAll()
                        }
                    for ((accountId, result) in profileResults) {
                        result.fold(
                            ifLeft = { err ->
                                if (err !is MiruError.NotFound) {
                                    pageFailedAccountIds += accountId
                                    if (firstProfileError == null) firstProfileError = err
                                }
                                logger.debug(
                                    "Unable to fetch Silo profiles for account {}: {}",
                                    accountId,
                                    sanitizeMessage(err.message),
                                )
                            },
                            ifRight = { profiles ->
                                if (profiles.isNotEmpty()) pageProfilesByUserId[accountId] = profiles
                            },
                        )
                    }
                }
                failedProfileCount += pageFailedAccountIds.size
                onPage(pageUsers, pageProfilesByUserId, pageFailedAccountIds)
            }.bind()

            if (failedProfileCount > 0) {
                val sampleError = firstProfileError
                logger.warn(
                    "Failed to fetch Silo profiles for {} of {} enabled account(s) ({}); skipping affected accounts",
                    failedProfileCount,
                    enabledAccountCount,
                    sanitizeMessage(sampleError?.message),
                )
                if (enabledAccountCount > 0 && failedProfileCount == enabledAccountCount && sampleError != null) {
                    raise(sampleError)
                }
            }
            UserRosterStreamSummary(complete = failedProfileCount == 0)
        }

    // Silo's GET /api/v2/admin/users/{id}/profiles is an unpaginated collection endpoint and
    // rejects unknown query parameters (such as `limit`) with HTTP 422 validation_failed.
    private suspend fun fetchAccountProfiles(accountId: String): Either<MiruError, List<SiloAccountProfileDto>> =
        either {
            val encodedId = URLEncoder.encode(accountId, StandardCharsets.UTF_8)
            val profiles = mutableListOf<SiloAccountProfileDto>()
            forEachCursorPage(
                itemsOf = SiloProfileCollectionDto::items,
                pageInfoOf = SiloProfileCollectionDto::page,
                fetchPage = { cursor ->
                    executeJsonGet<SiloProfileCollectionDto>(
                        url = "$baseUrl/api/v2/admin/users/$encodedId/profiles",
                        operation = "fetch user profiles",
                        notFoundResource = "User profiles",
                        notFoundId = accountId,
                    ) {
                        if (cursor != null) parameter("cursor", cursor)
                    }
                },
            ) { pageItems ->
                for (profile in pageItems) {
                    if (profile.id.isNotBlank()) profiles += profile
                }
            }.bind()
            profiles
        }

    private suspend fun <TPage, TItem> forEachCursorPage(
        itemsOf: (TPage) -> List<TItem>,
        pageInfoOf: (TPage) -> SiloPageInfoDto?,
        fetchPage: suspend (cursor: String?) -> Either<MiruError, TPage>,
        onPage: suspend (List<TItem>) -> Unit,
    ): Either<MiruError, Unit> =
        either {
            var cursor: String? = null
            var pages = 0
            val seenCursors = HashSet<String>()
            while (pages < MAX_CURSOR_PAGES) {
                pages++
                val page = fetchPage(cursor).bind()
                onPage(itemsOf(page))
                val pageInfo = pageInfoOf(page)
                val nextCursor = pageInfo?.nextCursor?.trim()?.takeIf { it.isNotEmpty() }
                if (pageInfo?.hasMore != true || nextCursor == null) break
                if (nextCursor == cursor || !seenCursors.add(nextCursor)) break
                cursor = nextCursor
            }
        }

    private suspend fun forEachCatalogPage(
        sectionKey: String,
        siloType: String?,
        includePeople: Boolean,
        onPage: (List<SiloAdminCatalogItemDto>) -> Unit,
    ): Either<MiruError, Unit> =
        forEachCursorPage(
            itemsOf = SiloCatalogItemCollectionDto::items,
            pageInfoOf = SiloCatalogItemCollectionDto::page,
            fetchPage = { cursor ->
                fetchAdminCatalogPage(
                    sectionKey = sectionKey,
                    siloType = siloType,
                    limit = SILO_MAX_PAGE_LIMIT,
                    cursor = cursor,
                    includePeople = includePeople,
                )
            },
            onPage = { items -> onPage(items) },
        )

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

        val outcome =
            sharedHttp
                .executeStreamingRaw(
                    url = url,
                    method = HttpMethod.Get,
                    operation = "fetch artwork",
                    notFoundResource = "Artwork",
                    notFoundId = path,
                    onRetryableResponse = { response, busyAttempt ->
                        computeArtworkBusyRetryDelayMs(response, path, busyAttempt)
                    },
                    onResponse = { response ->
                        Either.Right(
                            classifyArtworkResponse(
                                response = response,
                                path = path,
                                redirectDepth = redirectDepth,
                            ),
                        )
                    },
                ) {
                    header(HttpHeaders.Accept, acceptHeader)
                }.fold(
                    ifLeft = { err -> ArtworkAttemptOutcome.Done(err.left()) },
                    ifRight = { it },
                )

        return when (outcome) {
            is ArtworkAttemptOutcome.Done -> outcome.result
            is ArtworkAttemptOutcome.Redirect ->
                fetchArtworkBytes(
                    path = outcome.location,
                    acceptHeader = acceptHeader,
                    redirectDepth = redirectDepth + 1,
                )
        }
    }

    private fun computeArtworkBusyRetryDelayMs(
        response: HttpResponse,
        path: String,
        busyAttempt: Int,
    ): Long? {
        if (response.status != HttpStatusCode.ServiceUnavailable ||
            !path.startsWith(SILO_ITEM_POSTERS_PREFIX) ||
            busyAttempt >= MAX_ARTWORK_BUSY_RETRIES
        ) {
            return null
        }
        val busyRetryAfterSeconds =
            response.headers[HttpHeaders.RetryAfter]
                ?.trim()
                ?.toLongOrNull()
                ?.takeIf { it in 1L..MAX_ARTWORK_BUSY_RETRY_AFTER_SECONDS }
                ?: return null
        return (busyRetryAfterSeconds * MILLIS_PER_SECOND).coerceIn(RATE_LIMIT_MIN_DELAY_MS, ARTWORK_BUSY_MAX_DELAY_MS)
    }

    private suspend fun classifyArtworkResponse(
        response: HttpResponse,
        path: String,
        redirectDepth: Int,
    ): ArtworkAttemptOutcome {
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

    private fun isUnsupportedCatalogType(itemType: LibraryItemType?): Boolean =
        itemType in UNSUPPORTED_CATALOG_TYPES

    private fun mapSiloCatalogType(itemType: LibraryItemType?): String? =
        when (itemType) {
            LibraryItemType.MOVIE -> SILO_TYPE_MOVIE
            LibraryItemType.SHOW -> SILO_TYPE_SERIES
            LibraryItemType.EPISODE -> SILO_TYPE_EPISODE
            else -> null
        }

    private fun validateId(
        id: String,
        fieldName: String,
    ): Either<MiruError.ValidationError, String> = validateSiloId(id, fieldName)

    private fun validateArtworkParams(
        path: String,
        width: Int?,
        height: Int?,
    ): Either<MiruError.ValidationError, Unit> = validateSiloArtworkParams(path, width, height)

    private fun validateArtworkPath(path: String): Either<MiruError.ValidationError, String> =
        validateSiloArtworkPath(path)

    private fun hasControlChars(value: String): Boolean = hasSiloControlChars(value)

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
