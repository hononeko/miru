package app.hononeko.miru.adapter.jellyfin

import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.ArtworkFetchOptions
import app.hononeko.miru.adapter.LibraryItemType
import app.hononeko.miru.adapter.LibraryItemsPage
import app.hononeko.miru.adapter.LibrarySectionInfo
import app.hononeko.miru.adapter.LibrarySectionType
import app.hononeko.miru.adapter.MediaItemDetails
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.MediaServerEvent
import app.hononeko.miru.adapter.MediaServerHistoryPage
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.MediaUser
import app.hononeko.miru.adapter.MediaUserLibraryAccess
import app.hononeko.miru.adapter.MediaUserRoster
import app.hononeko.miru.adapter.http.MAX_ARTWORK_DIMENSION
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.adapter.http.ServerOrigin
import app.hononeko.miru.adapter.http.ServerOriginGuard
import app.hononeko.miru.adapter.http.ServerOriginViolationException
import app.hononeko.miru.adapter.http.createHardenedMediaServerHttpClient
import app.hononeko.miru.adapter.http.readBoundedArtworkBytes
import app.hononeko.miru.adapter.http.validateHttpOriginBeforeCredentials
import app.hononeko.miru.config.JellyfinConfig
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.left
import arrow.core.raise.either
import arrow.core.raise.ensure
import arrow.core.right
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.ResponseException
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerializationException
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap

private const val DEFAULT_REQUEST_TIMEOUT_MS = 15_000L
private const val DEFAULT_CONNECT_TIMEOUT_MS = 5_000L

internal fun jellyfinAllowedRestOrigins(baseUrl: String): Set<ServerOrigin> =
    setOfNotNull(ServerOrigin.fromHttpUrl(baseUrl))

fun createJellyfinHttpClient(
    engine: HttpClientEngine? = null,
    requestTimeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS,
    connectTimeoutMs: Long = DEFAULT_CONNECT_TIMEOUT_MS,
    allowedOrigins: Set<ServerOrigin>? = null,
): HttpClient =
    createHardenedMediaServerHttpClient(
        engine = engine,
        connectTimeoutMs = connectTimeoutMs,
    ) {
        expectSuccess = false
        followRedirects = false
        if (allowedOrigins != null) {
            install(ServerOriginGuard) {
                this.allowedOrigins = allowedOrigins
            }
        }
        install(ContentNegotiation) {
            json(MiruJson)
        }
        install(HttpTimeout) {
            requestTimeoutMillis = requestTimeoutMs
            connectTimeoutMillis = connectTimeoutMs
        }
    }

internal fun buildMediaBrowserAuthHeader(
    apiKey: String?,
    deviceId: String,
    version: String = "1.0.0",
): String {
    val safeDeviceId = sanitizeHeaderValue(deviceId).ifBlank { "miru" }
    val safeVersion = sanitizeHeaderValue(version).ifBlank { "1.0.0" }
    val safeToken = apiKey?.let(::sanitizeHeaderValue)?.takeIf { it.isNotBlank() }
    val params =
        buildList {
            add("Client" to "Miru")
            add("Device" to "Miru")
            add("DeviceId" to safeDeviceId)
            add("Version" to safeVersion)
            if (safeToken != null) add("Token" to safeToken)
        }
    return "MediaBrowser " + params.joinToString(", ") { (k, v) -> "$k=\"$v\"" }
}

private fun sanitizeHeaderValue(value: String): String =
    value.replace("\"", "").filter { ch -> ch.code >= 0x20 && ch.code != 0x7F }

private fun mapJellyfinErrorStatus(
    status: HttpStatusCode,
    operation: String,
    notFoundResource: String,
    notFoundId: String?,
): MiruError =
    when (status) {
        HttpStatusCode.Unauthorized,
        HttpStatusCode.Forbidden,
        ->
            MiruError.UpstreamAuthError(
                provider = JellyfinMediaServerAdapter.PROVIDER_NAME,
                message = "Jellyfin rejected authentication during $operation (HTTP ${status.value})",
            )

        HttpStatusCode.NotFound ->
            MiruError.NotFound(
                resource = notFoundResource,
                id = notFoundId,
            )

        else ->
            MiruError.UpstreamUnavailable(
                provider = JellyfinMediaServerAdapter.PROVIDER_NAME,
                message = "Jellyfin returned HTTP ${status.value} during $operation",
            )
    }

@Suppress("TooManyFunctions")
class JellyfinMediaServerAdapter(
    private val config: JellyfinConfig,
    private val httpClient: HttpClient = createJellyfinHttpClient(),
    private val eventSource: Flow<MediaServerEvent> = emptyFlow(),
    appVersion: String = "1.0.0",
) : MediaServerAdapter {
    override val serverType: String = PROVIDER_NAME
    override val capabilities: MediaServerCapabilities = JellyfinMediaServerProvider.CAPABILITIES

    private val logger = LoggerFactory.getLogger(JellyfinMediaServerAdapter::class.java)
    private val baseUrl: String = config.baseUrl.trimEnd('/')
    private val allowedOrigins: Set<ServerOrigin> = jellyfinAllowedRestOrigins(baseUrl)
    private val deviceId: String = config.clientIdentifier?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_DEVICE_ID
    private val authHeaderValue: String = buildMediaBrowserAuthHeader(config.apiKey, deviceId, appVersion)

    /** Each library's title item types, by section key, as of the last [fetchLibrarySections] */
    private val sectionTitleTypes = ConcurrentHashMap<String, String>()
    private val historyPlanMutex = Mutex()
    private var cachedHistoryPlan: HistoryExportPlan? = null

    private data class HistoryExportPlan(
        val users: List<MediaUser>,
        val sectionKeys: List<String>,
        val excludedSectionKeys: Set<String>,
        val allowedExternalUserIds: Set<String>?,
    ) {
        fun matches(
            excludedSectionKeys: Set<String>,
            allowedExternalUserIds: Set<String>?,
        ): Boolean =
            this.excludedSectionKeys == excludedSectionKeys &&
                this.allowedExternalUserIds == allowedExternalUserIds
    }

    private data class HistoryCursorState(
        val userIndex: Int,
        val sectionIndex: Int,
        val startIndex: Int,
    ) {
        fun encode(): String = "$userIndex:$sectionIndex:$startIndex"
    }

    override suspend fun checkHealth(): Either<MiruError, ServerIdentity> =
        executeJsonGet<JellyfinSystemInfoDto>(
            url = "$baseUrl/System/Info",
            operation = "check server health",
            notFoundResource = "Jellyfin system info",
        ).map(JellyfinMapper::mapServerIdentity)

    override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> =
        executeJsonGet<List<JellyfinSessionDto>>(
            url = "$baseUrl/Sessions",
            operation = "fetch active sessions",
            notFoundResource = "Jellyfin sessions",
        ).map(JellyfinMapper::mapSessions)

    override suspend fun fetchUsers(): Either<MiruError, List<MediaUser>> =
        executeJsonGet<List<JellyfinUserDto>>(
            url = "$baseUrl/Users",
            operation = "fetch users",
            notFoundResource = "Jellyfin users",
        ).map(JellyfinMapper::mapUsers)

    override suspend fun fetchUserRoster(): Either<MiruError, MediaUserRoster> =
        fetchUsers().map { users -> MediaUserRoster(users = users, complete = true) }

    override suspend fun fetchUserLibraryAccess(): Either<MiruError, List<MediaUserLibraryAccess>> =
        executeJsonGet<List<JellyfinUserDto>>(
            url = "$baseUrl/Users",
            operation = "fetch user library access",
            notFoundResource = "Jellyfin users",
        ).map(JellyfinMapper::mapUserLibraryAccess)

    override suspend fun fetchLibrarySections(): Either<MiruError, List<LibrarySectionInfo>> =
        either {
            val folders =
                executeJsonGet<List<JellyfinVirtualFolderDto>>(
                    url = "$baseUrl/Library/VirtualFolders",
                    operation = "fetch library sections",
                    notFoundResource = "Jellyfin virtual folders",
                ).bind()
            val collectionTypes = folders.associate { it.itemId?.trim().orEmpty() to it.collectionType }

            JellyfinMapper.mapLibrarySections(folders).map { section ->
                val collectionType = collectionTypes[section.sectionKey]
                if (JellyfinMapper.isMixedCollection(collectionType)) {
                    val (type, titleTypes) = classifyMixedLibrary(section.sectionKey)
                    sectionTitleTypes[section.sectionKey] = titleTypes
                    section.copy(type = type)
                } else {
                    sectionTitleTypes[section.sectionKey] = JellyfinMapper.titleItemTypes(collectionType)
                    section
                }
            }
        }

    /**
     * A mixed library holding only shows is counted like a TV library (series, seasons, episodes) and
     * one holding only movies like a movie library, as Jellyfin counts them. One holding both counts
     * its movies and series as titles.
     */
    private suspend fun classifyMixedLibrary(sectionKey: String): Pair<LibrarySectionType, String> {
        val series = countItems(sectionKey, "Series")
        val movies = countItems(sectionKey, "Movie")
        if (series.isLeft() || movies.isLeft()) {
            logger.warn("Could not inspect mixed Jellyfin library {}; counting its movies and series", sectionKey)
            return LibrarySectionType.OTHER to MIXED_TITLE_ITEM_TYPES
        }
        val seriesCount = series.getOrNull() ?: 0
        val movieCount = movies.getOrNull() ?: 0
        return when {
            seriesCount > 0 && movieCount == 0 -> LibrarySectionType.SHOW to "Series"
            movieCount > 0 && seriesCount == 0 -> LibrarySectionType.MOVIE to "Movie"
            else -> LibrarySectionType.OTHER to MIXED_TITLE_ITEM_TYPES
        }
    }

    /** The item types to use for a library when no type is requested; see [JellyfinMapper.titleItemTypes] */
    private suspend fun titleTypesFor(sectionKey: String): String {
        sectionTitleTypes[sectionKey]?.let { return it }
        fetchLibrarySections()
        return sectionTitleTypes[sectionKey] ?: JellyfinMapper.GENERIC_TITLE_ITEM_TYPES
    }

    override suspend fun fetchLibraryCount(
        sectionKey: String,
        itemType: LibraryItemType?,
    ): Either<MiruError, Int> =
        either {
            validateId(sectionKey, "sectionKey").bind()
            if (itemType == LibraryItemType.ARTIST) {
                val albumArtistCount = countAlbumArtists(sectionKey)
                if (albumArtistCount != null && albumArtistCount > 0) {
                    return@either albumArtistCount
                }
            }
            val includeTypes = mapIncludeItemTypes(itemType) ?: titleTypesFor(sectionKey)
            countItems(sectionKey, includeTypes).bind()
        }

    private suspend fun countAlbumArtists(sectionKey: String): Int? =
        executeJsonGet<JellyfinItemsQueryResponse>(
            url = "$baseUrl/Artists/AlbumArtists",
            operation = "fetch music artist count",
            notFoundResource = "Library section",
            notFoundId = sectionKey,
        ) {
            parameter("ParentId", sectionKey)
            parameter("StartIndex", 0)
            parameter("Limit", 0)
        }.fold(
            ifLeft = { null },
            ifRight = { it.totalRecordCount ?: 0 },
        )

    private suspend fun countItems(
        sectionKey: String,
        includeTypes: String,
    ): Either<MiruError, Int> =
        executeJsonGet<JellyfinItemsQueryResponse>(
            url = "$baseUrl/Items",
            operation = "fetch library count",
            notFoundResource = "Library section",
            notFoundId = sectionKey,
        ) {
            parameter("ParentId", sectionKey)
            parameter("Recursive", true)
            parameter("StartIndex", 0)
            parameter("Limit", 0)
            parameter("IncludeItemTypes", includeTypes)
        }.map { it.totalRecordCount ?: 0 }

    override suspend fun fetchLibraryItems(
        sectionKey: String,
        start: Int,
        size: Int,
        itemType: LibraryItemType?,
    ): Either<MiruError, LibraryItemsPage> =
        fetchLibraryItemsPage(
            sectionKey = sectionKey,
            start = start,
            size = size,
            itemType = itemType,
            sortBy = null,
            sortOrder = null,
        )

    override suspend fun fetchRecentLibraryItems(
        sectionKey: String,
        start: Int,
        size: Int,
        itemType: LibraryItemType?,
    ): Either<MiruError, LibraryItemsPage> =
        fetchLibraryItemsPage(
            sectionKey = sectionKey,
            start = start,
            size = size,
            itemType = itemType,
            sortBy = "DateCreated",
            sortOrder = "Descending",
        )

    private suspend fun fetchLibraryItemsPage(
        sectionKey: String,
        start: Int,
        size: Int,
        itemType: LibraryItemType?,
        sortBy: String?,
        sortOrder: String?,
    ): Either<MiruError, LibraryItemsPage> =
        either {
            validateId(sectionKey, "sectionKey").bind()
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
            val includeTypes = mapIncludeItemTypes(itemType) ?: titleTypesFor(sectionKey)
            val response =
                executeJsonGet<JellyfinItemsQueryResponse>(
                    url = "$baseUrl/Items",
                    operation = "fetch library items",
                    notFoundResource = "Library section",
                    notFoundId = sectionKey,
                ) {
                    parameter("ParentId", sectionKey)
                    parameter("Recursive", true)
                    parameter("StartIndex", start)
                    parameter("Limit", size)
                    parameter("Fields", ITEM_QUERY_FIELDS)
                    parameter("IncludeItemTypes", includeTypes)
                    if (sortBy != null) {
                        parameter("SortBy", sortBy)
                    }
                    if (sortOrder != null) {
                        parameter("SortOrder", sortOrder)
                    }
                }.bind()

            JellyfinMapper.mapLibraryItemsPage(
                sectionKey = sectionKey,
                requestedStart = start,
                response = response,
            )
        }

    override suspend fun fetchMediaDetails(ratingKey: String): Either<MiruError, MediaItemDetails> =
        either {
            validateId(ratingKey, "ratingKey").bind()
            val normalizedKey = ratingKey.trim()
            val item = fetchItemById(normalizedKey, "fetch media details").bind()

            val mediaType = JellyfinMapper.mapMediaType(item)
            val (parentSeason, grandparentSeries, ancestors) =
                coroutineScope {
                    val seasonDeferred =
                        if (mediaType == MediaType.EPISODE) {
                            async { fetchOptionalItem(item.seasonId) }
                        } else {
                            null
                        }
                    val seriesDeferred =
                        when (mediaType) {
                            MediaType.EPISODE -> async { fetchOptionalItem(item.seriesId) }
                            MediaType.SEASON -> async { fetchOptionalItem(item.seriesId ?: item.parentId) }
                            else -> null
                        }
                    val ancestorsDeferred = async { fetchOptionalAncestors(normalizedKey) }
                    Triple(seasonDeferred?.await(), seriesDeferred?.await(), ancestorsDeferred.await())
                }

            val librarySection = resolveLibraryAncestor(ancestors)
            JellyfinMapper.mapMediaItemDetails(
                item = item,
                parentSeason = parentSeason,
                grandparentSeries = grandparentSeries,
                librarySectionId = librarySection?.id ?: item.parentId,
                librarySectionTitle = librarySection?.name,
            )
        }

    override suspend fun fetchMediaChildren(
        ratingKey: String,
        allLeaves: Boolean,
    ): Either<MiruError, List<MediaItemDetails>> =
        either {
            validateId(ratingKey, "ratingKey").bind()
            val normalizedKey = ratingKey.trim()
            val children = linkedMapOf<String, MediaItemDetails>()
            var offset = 0
            var pageCount = 0
            do {
                pageCount++
                ensure(pageCount <= MAX_MEDIA_CHILDREN_PAGES) {
                    tooManyMediaChildrenError()
                }
                val response =
                    executeJsonGet<JellyfinItemsQueryResponse>(
                        url = "$baseUrl/Items",
                        operation = "fetch media children",
                        notFoundResource = "Media",
                        notFoundId = normalizedKey,
                    ) {
                        parameter("ParentId", normalizedKey)
                        parameter("Recursive", allLeaves)
                        parameter("StartIndex", offset)
                        parameter("Limit", MEDIA_CHILDREN_PAGE_SIZE)
                        parameter("Fields", ITEM_QUERY_FIELDS)
                        parameter("SortBy", "ParentIndexNumber,IndexNumber,SortName")
                        parameter("SortOrder", "Ascending")
                        if (allLeaves) {
                            parameter("IncludeItemTypes", "Movie,Episode,Audio,Video")
                        }
                    }.bind()
                val page = response.items.orEmpty()
                val total = response.totalRecordCount
                ensure(total == null || total <= MAX_MEDIA_CHILDREN) {
                    tooManyMediaChildrenError()
                }
                ensure(page.isNotEmpty() || (total ?: offset) <= offset) {
                    MiruError.UpstreamUnavailable(PROVIDER_NAME, "Jellyfin returned an incomplete media hierarchy")
                }
                for (entry in page) {
                    val key =
                        entry.id?.trim()?.takeIf { it.isNotEmpty() }
                            ?: raise(MiruError.UpstreamUnavailable(PROVIDER_NAME, "Jellyfin returned a media child without an id"))
                    ensure(key !in children) {
                        MiruError.UpstreamUnavailable(PROVIDER_NAME, "Jellyfin repeated a child while paging the media hierarchy")
                    }
                    ensure(children.size < MAX_MEDIA_CHILDREN) {
                        tooManyMediaChildrenError()
                    }
                    children[key] = JellyfinMapper.mapMediaItemDetails(item = entry)
                }
                offset += page.size
                val hasMore = if (total == null) page.size >= MEDIA_CHILDREN_PAGE_SIZE else offset < total
            } while (hasMore)
            children.values.toList()
        }

    override suspend fun fetchMediaSectionKey(ratingKey: String): Either<MiruError, String?> =
        either {
            validateId(ratingKey, "ratingKey").bind()
            val ancestors =
                executeJsonGet<List<JellyfinBaseItemDto>>(
                    url = "$baseUrl/Items/$ratingKey/Ancestors",
                    operation = "fetch media section",
                    notFoundResource = "Media",
                    notFoundId = ratingKey,
                ).fold(
                    ifLeft = { err ->
                        if (err is MiruError.NotFound) {
                            return@fold emptyList()
                        }
                        raise(err)
                    },
                    ifRight = { it },
                )
            resolveLibraryAncestor(ancestors)?.id?.trim()?.takeIf { it.isNotEmpty() }
                ?: fetchOptionalItem(ratingKey)?.parentId?.trim()?.takeIf { it.isNotEmpty() }
        }

    override fun mediaArtworkPath(
        ratingKey: String,
        isBackdrop: Boolean,
    ): String = "/Items/$ratingKey/Images/${if (isBackdrop) "Backdrop" else "Primary"}"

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

            suspend fun fetchOnce(
                preferWebp: Boolean,
                quality: Int?,
            ): Either<MiruError, ArtworkData> =
                executeStreamingRequest(
                    url = "$baseUrl$path",
                    acceptHeader = if (preferWebp) ARTWORK_WEBP_ACCEPT_HEADER else ARTWORK_ACCEPT_HEADER,
                    operation = "fetch artwork",
                    notFoundResource = "Artwork",
                    notFoundId = path,
                    onResponse = { response ->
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
                    },
                ) {
                    if (width != null) {
                        parameter("maxWidth", width)
                    }
                    if (height != null) {
                        parameter("maxHeight", height)
                    }
                    if (preferWebp) {
                        parameter("format", "Webp")
                    }
                    if (quality != null) {
                        parameter("quality", quality.coerceIn(MIN_ARTWORK_QUALITY, MAX_ARTWORK_QUALITY))
                    }
                }

            val primaryAttempt = fetchOnce(preferWebp = options.preferWebp, quality = options.quality)
            val fallbackAllowed =
                primaryAttempt is Either.Left &&
                    options.preferWebp &&
                    (primaryAttempt.value is MiruError.UpstreamUnavailable || primaryAttempt.value is MiruError.ValidationError)
            if (fallbackAllowed) {
                fetchOnce(preferWebp = false, quality = null).bind()
            } else {
                primaryAttempt.bind()
            }
        }

    override suspend fun terminateSession(
        sessionId: String,
        reason: String,
    ): Either<MiruError, Unit> =
        either {
            val (trimmedSessionId, trimmedReason) = validateTerminateParams(sessionId, reason).bind()
            if (trimmedReason.isNotEmpty()) {
                sendSessionMessageBestEffort(trimmedSessionId, trimmedReason)
            }
            executeRequest(
                url = "$baseUrl/Sessions/$trimmedSessionId/Playing/Stop",
                acceptHeader = ContentType.Application.Json.toString(),
                operation = "terminate session",
                notFoundResource = "Stream session",
                notFoundId = trimmedSessionId,
                method = HttpMethod.Post,
            ).bind()
        }

    override fun events(): Flow<MediaServerEvent> = eventSource

    private suspend fun sendSessionMessageBestEffort(
        sessionId: String,
        reason: String,
    ) {
        executeRequest(
            url = "$baseUrl/Sessions/$sessionId/Message",
            acceptHeader = ContentType.Application.Json.toString(),
            operation = "send termination message",
            notFoundResource = "Stream session",
            notFoundId = sessionId,
            method = HttpMethod.Post,
        ) {
            contentType(ContentType.Application.Json)
            setBody(JellyfinMessageRequest(header = "Miru", text = reason))
        }.onLeft { err ->
            logger.debug("Best-effort Jellyfin session message failed for '{}': {}", sessionId, sanitizeMessage(err.message))
        }
    }

    private suspend fun fetchOptionalItem(itemId: String?): JellyfinBaseItemDto? {
        val key = itemId?.trim()?.takeIf { it.isNotEmpty() && ID_REGEX.matches(it) } ?: return null
        return fetchItemById(key, "fetch parent media details").fold(
            ifLeft = { error ->
                logger.debug("Optional Jellyfin item lookup for '{}' failed: {}", key, sanitizeMessage(error.message))
                null
            },
            ifRight = { it },
        )
    }

    private suspend fun fetchItemById(
        itemId: String,
        operation: String,
    ): Either<MiruError, JellyfinBaseItemDto> =
        either {
            val response =
                executeJsonGet<JellyfinItemsQueryResponse>(
                    url = "$baseUrl/Items",
                    operation = operation,
                    notFoundResource = "Media",
                    notFoundId = itemId,
                ) {
                    parameter("Ids", itemId)
                    parameter("Fields", DETAILS_QUERY_FIELDS)
                }.bind()

            val items = response.items.orEmpty()
            items.firstOrNull { it.id.equals(itemId, ignoreCase = true) }
                ?: items.firstOrNull()
                ?: raise(MiruError.NotFound(resource = "Media", id = itemId))
        }

    private suspend fun fetchOptionalAncestors(itemId: String): List<JellyfinBaseItemDto> =
        executeJsonGet<List<JellyfinBaseItemDto>>(
            url = "$baseUrl/Items/$itemId/Ancestors",
            operation = "fetch item ancestors",
            notFoundResource = "Media ancestors",
            notFoundId = itemId,
        ).fold(
            ifLeft = { error ->
                logger.debug("Optional Jellyfin ancestors lookup for '{}' failed: {}", itemId, sanitizeMessage(error.message))
                emptyList()
            },
            ifRight = { it },
        )

    private fun resolveLibraryAncestor(ancestors: List<JellyfinBaseItemDto>): JellyfinBaseItemDto? =
        ancestors.firstOrNull { ancestor ->
            ancestor.type.equals("CollectionFolder", ignoreCase = true) ||
                ancestor.type.equals("UserView", ignoreCase = true)
        }

    private fun mapIncludeItemTypes(itemType: LibraryItemType?): String? =
        when (itemType) {
            null -> null
            LibraryItemType.MOVIE -> "Movie"
            LibraryItemType.SHOW -> "Series"
            LibraryItemType.SEASON -> "Season"
            LibraryItemType.EPISODE -> "Episode"
            LibraryItemType.ARTIST -> "MusicArtist"
            LibraryItemType.ALBUM -> "MusicAlbum"
            LibraryItemType.TRACK -> "Audio"
        }

    private suspend inline fun <reified T> executeJsonGet(
        url: String,
        operation: String,
        notFoundResource: String,
        notFoundId: String? = null,
        crossinline block: HttpRequestBuilder.() -> Unit = {},
    ): Either<MiruError, T> =
        either {
            val response =
                executeRequest(
                    url = url,
                    acceptHeader = ContentType.Application.Json.toString(),
                    operation = operation,
                    notFoundResource = notFoundResource,
                    notFoundId = notFoundId,
                    block = block,
                ).bind()

            val bodyText =
                try {
                    response.bodyAsText()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    raise(
                        MiruError.UpstreamUnavailable(
                            provider = PROVIDER_NAME,
                            message = "Failed reading Jellyfin response during $operation: ${sanitizeMessage(e.message)}",
                            cause = e,
                        ),
                    )
                }

            try {
                MiruJson.decodeFromString<T>(bodyText)
            } catch (e: SerializationException) {
                raise(
                    MiruError.UpstreamUnavailable(
                        provider = PROVIDER_NAME,
                        message = "Invalid JSON payload from Jellyfin during $operation",
                        cause = e,
                    ),
                )
            } catch (e: IllegalArgumentException) {
                raise(
                    MiruError.UpstreamUnavailable(
                        provider = PROVIDER_NAME,
                        message = "Malformed payload from Jellyfin during $operation",
                        cause = e,
                    ),
                )
            }
        }

    @Suppress("LongParameterList")
    private suspend inline fun executeRequest(
        url: String,
        acceptHeader: String,
        operation: String,
        notFoundResource: String,
        notFoundId: String? = null,
        method: HttpMethod = HttpMethod.Get,
        crossinline block: HttpRequestBuilder.() -> Unit = {},
    ): Either<MiruError, HttpResponse> {
        validateHttpOriginBeforeCredentials(url, allowedOrigins)?.let { violation ->
            return MiruError
                .UpstreamUnavailable(
                    provider = PROVIDER_NAME,
                    message = "Jellyfin request blocked during $operation: ${sanitizeMessage(violation.message)}",
                    cause = violation,
                ).left()
        }
        val response =
            try {
                httpClient.request(url) {
                    this.method = method
                    header(HttpHeaders.Authorization, authHeaderValue)
                    header(HttpHeaders.Accept, acceptHeader)
                    block()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ServerOriginViolationException) {
                return MiruError
                    .UpstreamUnavailable(
                        provider = PROVIDER_NAME,
                        message = "Jellyfin request blocked during $operation: ${sanitizeMessage(e.message)}",
                        cause = e,
                    ).left()
            } catch (e: ResponseException) {
                return mapJellyfinErrorStatus(e.response.status, operation, notFoundResource, notFoundId).left()
            } catch (e: Exception) {
                return MiruError
                    .UpstreamUnavailable(
                        provider = PROVIDER_NAME,
                        message = "Jellyfin request failed during $operation: ${sanitizeMessage(e.message)}",
                        cause = e,
                    ).left()
            }

        return if (response.status.isSuccess()) {
            response.right()
        } else {
            mapJellyfinErrorStatus(response.status, operation, notFoundResource, notFoundId).left()
        }
    }

    @Suppress("LongParameterList")
    private suspend inline fun <T> executeStreamingRequest(
        url: String,
        acceptHeader: String,
        operation: String,
        notFoundResource: String,
        notFoundId: String? = null,
        method: HttpMethod = HttpMethod.Get,
        crossinline onResponse: suspend (HttpResponse) -> Either<MiruError, T>,
        crossinline block: HttpRequestBuilder.() -> Unit = {},
    ): Either<MiruError, T> {
        validateHttpOriginBeforeCredentials(url, allowedOrigins)?.let { violation ->
            return MiruError
                .UpstreamUnavailable(
                    provider = PROVIDER_NAME,
                    message = "Jellyfin request blocked during $operation: ${sanitizeMessage(violation.message)}",
                    cause = violation,
                ).left()
        }
        return try {
            httpClient
                .prepareRequest(url) {
                    this.method = method
                    header(HttpHeaders.Authorization, authHeaderValue)
                    header(HttpHeaders.Accept, acceptHeader)
                    block()
                }.execute { response ->
                    if (response.status.isSuccess()) {
                        onResponse(response)
                    } else {
                        mapJellyfinErrorStatus(response.status, operation, notFoundResource, notFoundId).left()
                    }
                }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ServerOriginViolationException) {
            MiruError
                .UpstreamUnavailable(
                    provider = PROVIDER_NAME,
                    message = "Jellyfin request blocked during $operation: ${sanitizeMessage(e.message)}",
                    cause = e,
                ).left()
        } catch (e: ResponseException) {
            mapJellyfinErrorStatus(e.response.status, operation, notFoundResource, notFoundId).left()
        } catch (e: Exception) {
            MiruError
                .UpstreamUnavailable(
                    provider = PROVIDER_NAME,
                    message = "Jellyfin request failed during $operation: ${sanitizeMessage(e.message)}",
                    cause = e,
                ).left()
        }
    }

    private fun validateId(
        id: String,
        fieldName: String,
    ): Either<MiruError.ValidationError, Unit> =
        if (id.isNotBlank() && ID_REGEX.matches(id)) {
            Unit.right()
        } else {
            MiruError
                .ValidationError(
                    message = "Invalid $fieldName",
                    fieldErrors = mapOf(fieldName to "must match ^[A-Za-z0-9_-]+$"),
                ).left()
        }

    private fun validateArtworkParams(
        path: String,
        width: Int?,
        height: Int?,
    ): Either<MiruError.ValidationError, Unit> =
        either {
            val errors = linkedMapOf<String, String>()
            if (!isSafeJellyfinImagePath(path)) {
                errors["path"] = "must be a safe relative Jellyfin image path"
            }
            if (width != null && (width <= 0 || width > MAX_ARTWORK_DIMENSION)) {
                errors["width"] = "must be between 1 and $MAX_ARTWORK_DIMENSION"
            }
            if (height != null && (height <= 0 || height > MAX_ARTWORK_DIMENSION)) {
                errors["height"] = "must be between 1 and $MAX_ARTWORK_DIMENSION"
            }
            ensure(errors.isEmpty()) {
                MiruError.ValidationError(
                    message = "Invalid artwork request parameters",
                    fieldErrors = errors,
                )
            }
        }

    private fun isSafeJellyfinImagePath(path: String): Boolean {
        if (path.isBlank() || path.contains('\\')) {
            return false
        }
        if (path.contains("..") || path.lowercase().contains("%2e%2e")) {
            return false
        }
        if (path.any { ch -> ch.code < ASCII_SPACE || ch.code == ASCII_DEL }) {
            return false
        }
        return SAFE_IMAGE_PATH_REGEX.matches(path)
    }

    private fun validateTerminateParams(
        sessionId: String,
        reason: String,
    ): Either<MiruError.ValidationError, Pair<String, String>> =
        either {
            val trimmedSessionId = sessionId.trim()
            val trimmedReason = reason.trim()
            val errors = linkedMapOf<String, String>()
            if (trimmedSessionId.isEmpty() ||
                trimmedSessionId.length > MAX_TERMINATION_SESSION_ID_LENGTH ||
                !ID_REGEX.matches(trimmedSessionId)
            ) {
                errors["sessionId"] = "must be a valid Jellyfin session identifier"
            }
            if (trimmedReason.length > MAX_TERMINATION_REASON_LENGTH || hasControlChars(reason)) {
                errors["reason"] =
                    "must be at most $MAX_TERMINATION_REASON_LENGTH characters without control characters"
            }
            ensure(errors.isEmpty()) {
                MiruError.ValidationError(
                    message = "Invalid stream termination parameters",
                    fieldErrors = errors,
                )
            }
            trimmedSessionId to trimmedReason
        }

    private fun hasControlChars(value: String): Boolean =
        value.any { ch -> ch.code < ASCII_SPACE || ch.code == ASCII_DEL }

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
            val initialState = parseHistoryCursor(cursor).bind()
            val normalizedExcluded =
                excludedSectionKeys
                    .mapNotNull { it.trim().takeIf(String::isNotEmpty) }
                    .toSet()
            val normalizedAllowedUsers =
                allowedExternalUserIds?.mapNotNull { it.trim().takeIf(String::isNotEmpty) }?.toSet()
            val plan =
                resolveHistoryPlan(
                    refresh = cursor == null,
                    excludedSectionKeys = normalizedExcluded,
                    allowedExternalUserIds = normalizedAllowedUsers,
                ).bind()
            if (plan.users.isEmpty() || plan.sectionKeys.isEmpty()) {
                return@either MediaServerHistoryPage(items = emptyList(), nextCursor = null, totalEstimated = 0)
            }
            fetchNextNonEmptyHistoryPage(
                plan = plan,
                initialState = initialState,
                pageSize = pageSize,
                sinceMs = sinceMs,
            ).bind()
        }

    private suspend fun fetchNextNonEmptyHistoryPage(
        plan: HistoryExportPlan,
        initialState: HistoryCursorState,
        pageSize: Int,
        sinceMs: Long?,
    ): Either<MiruError, MediaServerHistoryPage> =
        either {
            var state: HistoryCursorState? = initialState
            var totalUnsupported = 0
            var summedTotalEstimate = 0
            var allEstimatesKnown = true
            val isSingleBucket = plan.users.size == 1 && plan.sectionKeys.size == 1

            while (state != null) {
                val current = state
                if (current.userIndex >= plan.users.size) {
                    return@either MediaServerHistoryPage(
                        items = emptyList(),
                        nextCursor = null,
                        totalEstimated = if (allEstimatesKnown) summedTotalEstimate else null,
                        skippedUnsupportedMedia = totalUnsupported,
                    )
                }
                if (current.sectionIndex >= plan.sectionKeys.size) {
                    state = HistoryCursorState(userIndex = current.userIndex + 1, sectionIndex = 0, startIndex = 0)
                    continue
                }

                val user = plan.users[current.userIndex]
                val sectionKey = plan.sectionKeys[current.sectionIndex]
                val response =
                    executeJsonGet<JellyfinItemsQueryResponse>(
                        url = "$baseUrl/Users/${user.externalId}/Items",
                        operation = "fetch playback history",
                        notFoundResource = "Jellyfin playback history",
                        notFoundId = "${user.externalId}:$sectionKey",
                    ) {
                        parameter("ParentId", sectionKey)
                        parameter("Filters", "IsPlayed")
                        parameter("Recursive", true)
                        parameter("IncludeItemTypes", HISTORY_ITEM_TYPES)
                        parameter("SortBy", "DatePlayed")
                        parameter("SortOrder", "Descending")
                        parameter("StartIndex", current.startIndex)
                        parameter("Limit", pageSize)
                        parameter("Fields", HISTORY_QUERY_FIELDS)
                    }.bind()

                val rawItems = response.items.orEmpty()
                val mapped = JellyfinMapper.mapHistoryItems(user, sectionKey, rawItems, sinceMs)
                totalUnsupported += mapped.skippedUnsupportedMedia
                val recordCount = response.totalRecordCount
                if (current.startIndex == 0) {
                    if (recordCount != null) {
                        summedTotalEstimate += recordCount
                    } else {
                        allEstimatesKnown = false
                    }
                }

                val nextStart = current.startIndex + rawItems.size
                val hasMoreInSection =
                    !mapped.hitSinceBoundary &&
                        rawItems.isNotEmpty() &&
                        if (recordCount != null) nextStart < recordCount else rawItems.size >= pageSize
                val nextState = advanceHistoryCursor(plan, current, hasMoreInSection, nextStart)

                if (mapped.entries.isNotEmpty() || nextState == null) {
                    val totalEstimated =
                        when {
                            isSingleBucket -> recordCount
                            nextState == null && initialState == HistoryCursorState(0, 0, 0) && allEstimatesKnown ->
                                summedTotalEstimate
                            else -> null
                        }
                    return@either MediaServerHistoryPage(
                        items = mapped.entries,
                        nextCursor = nextState?.encode(),
                        totalEstimated = totalEstimated,
                        skippedUnsupportedMedia = totalUnsupported,
                    )
                }
                state = nextState
            }

            MediaServerHistoryPage(items = emptyList(), nextCursor = null, skippedUnsupportedMedia = totalUnsupported)
        }

    private fun advanceHistoryCursor(
        plan: HistoryExportPlan,
        current: HistoryCursorState,
        hasMoreInSection: Boolean,
        nextStart: Int,
    ): HistoryCursorState? =
        when {
            hasMoreInSection -> current.copy(startIndex = nextStart)
            current.sectionIndex + 1 < plan.sectionKeys.size ->
                HistoryCursorState(userIndex = current.userIndex, sectionIndex = current.sectionIndex + 1, startIndex = 0)
            current.userIndex + 1 < plan.users.size ->
                HistoryCursorState(userIndex = current.userIndex + 1, sectionIndex = 0, startIndex = 0)
            else -> null
        }

    private suspend fun resolveHistoryPlan(
        refresh: Boolean,
        excludedSectionKeys: Set<String>,
        allowedExternalUserIds: Set<String>?,
    ): Either<MiruError, HistoryExportPlan> =
        either {
            historyPlanMutex.withLock {
                val existing = cachedHistoryPlan
                if (!refresh && existing != null && existing.matches(excludedSectionKeys, allowedExternalUserIds)) {
                    return@either existing
                }
            }
            val compactAllowed =
                allowedExternalUserIds?.mapTo(HashSet()) { it.replace("-", "").lowercase() }
            val users =
                fetchUsers()
                    .bind()
                    .filter { user ->
                        ID_REGEX.matches(user.externalId) &&
                            (
                                allowedExternalUserIds == null ||
                                    user.externalId in allowedExternalUserIds ||
                                    (compactAllowed != null && user.externalId.replace("-", "").lowercase() in compactAllowed)
                            )
                    }.sortedBy { it.externalId }
            val sectionKeys =
                if (users.isEmpty()) {
                    emptyList()
                } else {
                    fetchLibrarySections()
                        .bind()
                        .filter { it.type != LibrarySectionType.PHOTO && it.sectionKey !in excludedSectionKeys }
                        .map { it.sectionKey }
                        .distinct()
                        .sorted()
                }
            val plan =
                HistoryExportPlan(
                    users = users,
                    sectionKeys = sectionKeys,
                    excludedSectionKeys = excludedSectionKeys,
                    allowedExternalUserIds = allowedExternalUserIds,
                )
            historyPlanMutex.withLock { cachedHistoryPlan = plan }
            plan
        }

    private fun parseHistoryCursor(cursor: String?): Either<MiruError.ValidationError, HistoryCursorState> =
        either {
            val trimmed = cursor?.trim()?.takeIf { it.isNotEmpty() } ?: return@either HistoryCursorState(0, 0, 0)
            val parts = trimmed.split(':')
            ensure(parts.size == 3) {
                invalidHistoryCursorError()
            }
            val u = parts[0].toIntOrNull()
            val s = parts[1].toIntOrNull()
            val o = parts[2].toIntOrNull()
            ensure(u != null && s != null && o != null && u >= 0 && s >= 0 && o >= 0) {
                invalidHistoryCursorError()
            }
            HistoryCursorState(userIndex = u, sectionIndex = s, startIndex = o)
        }

    private fun invalidHistoryCursorError(): MiruError.ValidationError =
        MiruError.ValidationError(
            message = "Invalid history pagination cursor",
            fieldErrors = mapOf("cursor" to "must have format '<userIndex>:<sectionIndex>:<startIndex>'"),
        )

    private fun sanitizeMessage(raw: String?): String {
        val text = raw?.takeIf { it.isNotBlank() } ?: "unexpected upstream error"
        return if (config.apiKey.isNotEmpty()) {
            text.replace(config.apiKey, "***")
        } else {
            text
        }
    }

    companion object {
        const val PROVIDER_NAME = "jellyfin"
        private const val DEFAULT_DEVICE_ID = "miru"
        private const val ARTWORK_ACCEPT_HEADER = "image/*, */*;q=0.8"
        private const val ARTWORK_WEBP_ACCEPT_HEADER = "image/webp, image/jpeg, image/*;q=0.8"
        private const val MIN_ARTWORK_QUALITY = 1
        private const val MAX_ARTWORK_QUALITY = 100
        private const val DEFAULT_ARTWORK_CONTENT_TYPE = "application/octet-stream"
        private const val ITEM_QUERY_FIELDS = "MediaSources,MediaStreams,DateCreated,Overview,Genres,Studios,People,ParentId,ProviderIds"
        private const val HISTORY_ITEM_TYPES = "Movie,Episode,Audio"
        private const val HISTORY_QUERY_FIELDS =
            "ProviderIds,RunTimeTicks,SeriesId,SeasonId,IndexNumber,ParentIndexNumber,ProductionYear,PremiereDate"
        private const val DETAILS_QUERY_FIELDS =
            "Overview,Genres,Studios,People,MediaSources,MediaStreams,DateCreated,ChildCount,RecursiveItemCount,ParentId,ProviderIds"
        private const val ASCII_SPACE = 0x20
        private const val ASCII_DEL = 0x7F
        private const val MAX_TERMINATION_SESSION_ID_LENGTH = 256
        private const val MAX_TERMINATION_REASON_LENGTH = 500
        private const val MEDIA_CHILDREN_PAGE_SIZE = 200
        internal const val MAX_MEDIA_CHILDREN = 5_000
        private const val MAX_MEDIA_CHILDREN_PAGES = 30
        private const val MIXED_TITLE_ITEM_TYPES = "Movie,Series"
        private val ID_REGEX = Regex("^[A-Za-z0-9_-]+$")
        private val SAFE_IMAGE_PATH_REGEX =
            Regex("^/(?:Items|Users)/[A-Za-z0-9_-]+/Images/[A-Za-z0-9_-]+(?:/[0-9]+)?$")

        private fun tooManyMediaChildrenError(): MiruError.ValidationError =
            MiruError.ValidationError(
                message = "Media item exceeds maximum supported children ($MAX_MEDIA_CHILDREN)",
                fieldErrors = mapOf("ratingKey" to "container has more than $MAX_MEDIA_CHILDREN child items"),
            )
    }
}
