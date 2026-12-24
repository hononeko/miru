package app.hononeko.miru.adapter.dispatcharr

import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.LibraryItemType
import app.hononeko.miru.adapter.LibraryItemsPage
import app.hononeko.miru.adapter.LibrarySectionInfo
import app.hononeko.miru.adapter.MediaItemDetails
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.MediaServerProviderCatalog
import app.hononeko.miru.adapter.MediaUser
import app.hononeko.miru.adapter.MediaUserLibraryAccess
import app.hononeko.miru.adapter.ServerCredentials
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.left
import arrow.core.raise.either
import io.ktor.client.HttpClient
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import org.slf4j.LoggerFactory

private const val CHANNEL_CACHE_TTL_MS = 5L * 60L * 1_000L
private const val EPG_CACHE_TTL_MS = 60L * 1_000L
private val SAFE_LOGO_PATH_REGEX = Regex("""^/api/channels/logos/(\d+)/cache/?$""")

/**
 * [MediaServerAdapter] for Dispatcharr Live TV proxy instances (`ENABLE_LIVE_TV=true`).
 *
 * - Authenticates via Personal API Key (`X-API-Key`) or JWT (`/api/accounts/token/` + refresh).
 * - Polls `/proxy/ts/status` and enriches active channels with short-TTL cached `/api/channels/channels/`
 *   metadata and fail-open `POST /api/epg/current-programs/` lookups.
 * - Restricts `fetchArtwork` strictly to same-origin `/api/channels/logos/{id}/cache` paths under
 *   [app.hononeko.miru.adapter.http.ServerOriginGuard] with redirects disabled.
 *
 * Note: Dispatcharr's upstream `/proxy/ts/status` endpoint caps `clients` at 10 entries per channel.
 */
@Suppress("TooManyFunctions")
class DispatcharrMediaServerAdapter(
    private val authSession: DispatcharrAuthSession,
    private val clock: () -> Long = System::currentTimeMillis,
) : MediaServerAdapter {
    constructor(
        baseUrl: String,
        credentials: ServerCredentials,
        httpClient: HttpClient =
            createDispatcharrHttpClient(
                allowedOrigins = dispatcharrAllowedOrigins(baseUrl),
            ),
        clock: () -> Long = System::currentTimeMillis,
    ) : this(
        authSession = DispatcharrAuthSession(baseUrl = baseUrl, credentials = credentials, httpClient = httpClient),
        clock = clock,
    )

    private data class CachedChannels(
        val byUuid: Map<String, DispatcharrChannelDto>,
        val cachedAtMs: Long,
    )

    private data class CachedEpgEntry(
        val program: DispatcharrCurrentProgramDto?,
        val cachedAtMs: Long,
    )

    private val logger = LoggerFactory.getLogger(DispatcharrMediaServerAdapter::class.java)
    private val channelCacheMutex = Mutex()
    private val epgCacheMutex = Mutex()

    @Volatile
    private var cachedChannels: CachedChannels? = null
    private val epgCache = HashMap<String, CachedEpgEntry>()

    override val serverType: String = PROVIDER_NAME
    override val capabilities: MediaServerCapabilities = DispatcharrMediaServerProvider.CAPABILITIES

    override suspend fun checkHealth(): Either<MiruError, ServerIdentity> =
        either {
            // /api/core/version/ is AllowAny upstream; probe authenticated admin /proxy/ts/status first
            // to prove valid credentials and admin permissions.
            val statusJson = authSession.getJson("/proxy/ts/status", resourceHint = "proxy status").bind()
            decodeProxyStatus(statusJson).bind()

            val version =
                authSession
                    .getPublicJson("/api/core/version/")
                    .getOrNull()
                    ?.let { raw -> Either.catch { MiruJson.decodeFromString<DispatcharrVersionDto>(raw) }.getOrNull() }
                    ?.version
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: "unknown"

            ServerIdentity(
                machineIdentifier = DispatcharrMapper.deterministicMachineId(authSession.normalizedBaseUrl),
                friendlyName = DispatcharrMediaServerProvider.DISPLAY_NAME,
                version = version,
                platform = DispatcharrMediaServerProvider.DISPLAY_NAME,
            )
        }

    override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> =
        either {
            val statusJson = authSession.getJson("/proxy/ts/status", resourceHint = "proxy status").bind()
            val status = decodeProxyStatus(statusJson).bind()
            if (status.channels.isEmpty()) {
                return@either emptyList()
            }

            val activeChannelUuids =
                status.channels
                    .filter { it.clients.isNotEmpty() }
                    .mapNotNull { it.channelId.trim().takeIf(String::isNotEmpty) }
                    .distinct()
            if (activeChannelUuids.isEmpty()) {
                return@either emptyList()
            }

            val channelsByUuid = loadChannelsCached()
            val programsByUuid = loadCurrentProgramsCached(activeChannelUuids)
            DispatcharrMapper.mapActiveSessions(
                status = status,
                channelsByUuid = channelsByUuid,
                currentProgramsByUuid = programsByUuid,
                nowMs = clock(),
            )
        }

    override suspend fun fetchUsers(): Either<MiruError, List<MediaUser>> = Either.Right(emptyList())

    override suspend fun fetchUserLibraryAccess(): Either<MiruError, List<MediaUserLibraryAccess>> =
        Either.Right(emptyList())

    override suspend fun fetchLibrarySections(): Either<MiruError, List<LibrarySectionInfo>> =
        Either.Right(emptyList())

    override suspend fun fetchLibraryCount(
        sectionKey: String,
        itemType: LibraryItemType?,
    ): Either<MiruError, Int> = Either.Right(0)

    override suspend fun fetchLibraryItems(
        sectionKey: String,
        start: Int,
        size: Int,
        itemType: LibraryItemType?,
    ): Either<MiruError, LibraryItemsPage> =
        Either.Right(LibraryItemsPage(totalSize = 0, offset = start, items = emptyList()))

    override suspend fun fetchMediaDetails(ratingKey: String): Either<MiruError, MediaItemDetails> =
        MiruError.NotFound("Media item", ratingKey).left()

    override fun mediaArtworkPath(
        ratingKey: String,
        isBackdrop: Boolean,
    ): String? {
        if (isBackdrop) return null
        val channelId = DispatcharrMapper.parseChannelIdFromRatingKey(ratingKey) ?: return null
        val info = cachedChannels?.byUuid?.get(channelId) ?: return null
        val logoId = info.effectiveLogoId ?: info.logoId
        return DispatcharrMapper.logoArtworkPath(logoId)
    }

    override suspend fun fetchArtwork(
        path: String,
        width: Int?,
        height: Int?,
    ): Either<MiruError, ArtworkData> {
        val trimmed = path.trim()
        val match = SAFE_LOGO_PATH_REGEX.matchEntire(trimmed)
        if (match == null) {
            return MiruError
                .ValidationError(
                    message = "Unsupported Dispatcharr artwork path",
                    fieldErrors = mapOf("path" to "must match /api/channels/logos/{id}/cache"),
                ).left()
        }
        val logoId = match.groupValues[1]
        val canonicalPath = "/api/channels/logos/$logoId/cache"
        return authSession.getBytes(canonicalPath, resourceHint = canonicalPath)
    }

    override suspend fun terminateSession(
        sessionId: String,
        reason: String,
    ): Either<MiruError, Unit> =
        MiruError
            .Conflict("Dispatcharr servers do not support remote stream termination.")
            .left()

    private suspend fun loadChannelsCached(): Map<String, DispatcharrChannelDto> {
        val nowMs = clock()
        cachedChannels?.let { cached ->
            if (nowMs - cached.cachedAtMs < CHANNEL_CACHE_TTL_MS) {
                return cached.byUuid
            }
        }
        return channelCacheMutex.withLock {
            val current = cachedChannels
            val lockedNow = clock()
            if (current != null && lockedNow - current.cachedAtMs < CHANNEL_CACHE_TTL_MS) {
                return@withLock current.byUuid
            }
            val fetched =
                authSession.getJson("/api/channels/channels/", resourceHint = "channels").fold(
                    ifLeft = { err ->
                        logger.debug("Dispatcharr channel metadata lookup failed (continuing fail-open): {}", err.message)
                        return@withLock current?.byUuid.orEmpty()
                    },
                    ifRight = { raw -> decodeChannelList(raw) },
                )
            val byUuid =
                fetched
                    .mapNotNull { ch ->
                        val uuid = ch.uuid?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                        uuid to ch
                    }.toMap()
            cachedChannels = CachedChannels(byUuid = byUuid, cachedAtMs = lockedNow)
            byUuid
        }
    }

    private suspend fun loadCurrentProgramsCached(channelUuids: List<String>): Map<String, DispatcharrCurrentProgramDto> {
        val nowMs = clock()
        val resolved = HashMap<String, DispatcharrCurrentProgramDto>(channelUuids.size)
        val staleUuids = ArrayList<String>()

        epgCacheMutex.withLock {
            for (uuid in channelUuids) {
                val entry = epgCache[uuid]
                if (entry != null && nowMs - entry.cachedAtMs < EPG_CACHE_TTL_MS) {
                    entry.program?.let { resolved[uuid] = it }
                } else {
                    staleUuids += uuid
                }
            }
        }
        if (staleUuids.isEmpty()) return resolved

        val payload = MiruJson.encodeToString(DispatcharrCurrentProgramsRequestDto(channelUuids = staleUuids))
        val fetched =
            authSession.postJson("/api/epg/current-programs/", payload, resourceHint = "epg current programs").fold(
                ifLeft = { err ->
                    logger.debug("Dispatcharr EPG lookup failed (continuing fail-open): {}", err.message)
                    epgCacheMutex.withLock {
                        for (uuid in staleUuids) {
                            epgCache[uuid]?.program?.let { resolved[uuid] = it }
                        }
                    }
                    return resolved
                },
                ifRight = { raw ->
                    Either.catch { MiruJson.decodeFromString<List<DispatcharrCurrentProgramDto>>(raw) }.getOrNull().orEmpty()
                },
            )

        val fetchedByUuid =
            fetched
                .mapNotNull { prog ->
                    val uuid = prog.channelUuid?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                    uuid to prog
                }.toMap()
        val updatedAtMs = clock()
        epgCacheMutex.withLock {
            for (uuid in staleUuids) {
                val prog = fetchedByUuid[uuid]
                epgCache[uuid] = CachedEpgEntry(program = prog, cachedAtMs = updatedAtMs)
                if (prog != null) {
                    resolved[uuid] = prog
                }
            }
        }
        return resolved
    }

    private fun decodeProxyStatus(raw: String): Either<MiruError, DispatcharrProxyStatusResponseDto> =
        Either
            .catch { MiruJson.decodeFromString<DispatcharrProxyStatusResponseDto>(raw) }
            .mapLeft {
                MiruError.UpstreamUnavailable(
                    provider = PROVIDER_NAME,
                    message = "Failed to decode Dispatcharr proxy status response.",
                )
            }

    private fun decodeChannelList(raw: String): List<DispatcharrChannelDto> {
        val element = Either.catch { MiruJson.parseToJsonElement(raw) }.getOrNull() ?: return emptyList()
        return when (element) {
            is JsonArray ->
                Either.catch { MiruJson.decodeFromString<List<DispatcharrChannelDto>>(raw) }.getOrNull().orEmpty()
            is JsonObject ->
                Either.catch { MiruJson.decodeFromString<DispatcharrPaginatedChannelsDto>(raw).results }.getOrNull().orEmpty()
            else -> emptyList()
        }
    }

    companion object {
        const val PROVIDER_NAME = MediaServerProviderCatalog.DISPATCHARR
    }
}
