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
import app.hononeko.miru.adapter.http.ServerOrigin
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.left
import arrow.core.raise.either
import arrow.core.right
import io.ktor.client.HttpClient
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import org.slf4j.LoggerFactory
import java.net.URI

private const val CHANNEL_CACHE_TTL_MS = 5L * 60L * 1_000L
private const val MAX_CHANNEL_PAGES = 50
private const val MAX_OBSERVED_STATUS_LOGO_IDS = 2_048
private const val EPG_CACHE_TTL_MS = 60L * 1_000L
private const val EPG_FAIL_OPEN_MAX_AGE_MS = 5L * 60L * 1_000L
private const val MAX_EPG_CACHE_ENTRIES = 1_024
private const val LRU_INITIAL_CAPACITY = 64
private const val LRU_LOAD_FACTOR = 0.75f
private const val CHANNELS_PATH = "/api/channels/channels/"
private const val CHANNEL_LOGO_MARKER_PREFIX = "dispatcharr-channel-logo:"
private const val ASCII_SPACE = 0x20
private const val ASCII_DEL = 0x7F
private val SAFE_LOGO_PATH_REGEX = Regex("""^/api/channels/logos/(\d+)/cache/?$""")
private val SAFE_CHANNEL_ID_REGEX = Regex("""^[A-Za-z0-9._-]+$""")

/**
 * [MediaServerAdapter] for Dispatcharr Live TV proxy instances (`ENABLE_LIVE_TV=true`).
 *
 * - Authenticates via Personal API Key (`X-API-Key`) or JWT (`/api/accounts/token/` + refresh).
 * - Polls `/proxy/ts/status` and enriches active channels with short-TTL cached `/api/channels/channels/`
 *   metadata (following same-origin DRF `next` pagination) and fail-open `POST /api/epg/current-programs/`
 *   lookups.
 * - Restricts `fetchArtwork` strictly to same-origin `/api/channels/logos/{id}/cache` paths or lazy
 *   `dispatcharr-channel-logo:{channelId}` markers resolved through [loadChannelsCachedStrict] under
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

    private data class ChannelPage(
        val channels: List<DispatcharrChannelDto>,
        val next: String?,
    )

    private data class CachedEpgEntry(
        val program: DispatcharrCurrentProgramDto?,
        val cachedAtMs: Long,
        val endTimeMs: Long?,
    ) {
        fun isFresh(nowMs: Long): Boolean =
            nowMs - cachedAtMs < EPG_CACHE_TTL_MS && (endTimeMs == null || nowMs < endTimeMs)

        fun isUsableFailOpen(nowMs: Long): Boolean {
            if (program == null) return false
            return if (endTimeMs != null) {
                nowMs < endTimeMs
            } else {
                nowMs - cachedAtMs < EPG_FAIL_OPEN_MAX_AGE_MS
            }
        }
    }

    private val logger = LoggerFactory.getLogger(DispatcharrMediaServerAdapter::class.java)
    private val channelCacheMutex = Mutex()
    private val epgCacheMutex = Mutex()
    private val observedStatusLogoIdsLock = Any()
    private val baseSubpath: String =
        Either
            .catch { URI(authSession.normalizedBaseUrl).rawPath }
            .getOrNull()
            ?.trimEnd('/')
            .orEmpty()

    @Volatile
    private var cachedChannels: CachedChannels? = null
    private val observedStatusLogoIds =
        object : LinkedHashMap<String, Int>(LRU_INITIAL_CAPACITY, LRU_LOAD_FACTOR, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>): Boolean =
                size > MAX_OBSERVED_STATUS_LOGO_IDS
        }
    private val epgCache =
        object : LinkedHashMap<String, CachedEpgEntry>(LRU_INITIAL_CAPACITY, LRU_LOAD_FACTOR, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedEpgEntry>): Boolean =
                size > MAX_EPG_CACHE_ENTRIES
        }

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
                    ?.let { raw -> Either.catch { DispatcharrJson.decodeFromString<DispatcharrVersionDto>(raw) }.getOrNull() }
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
            recordObservedStatusLogos(status.channels)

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
        resolveCachedLogoId(channelId)?.let { return DispatcharrMapper.logoArtworkPath(it) }
        if (!isValidChannelId(channelId)) return null
        return "$CHANNEL_LOGO_MARKER_PREFIX$channelId"
    }

    override suspend fun fetchArtwork(
        path: String,
        width: Int?,
        height: Int?,
    ): Either<MiruError, ArtworkData> {
        val trimmed = path.trim()
        if (trimmed.startsWith(CHANNEL_LOGO_MARKER_PREFIX)) {
            return fetchChannelMarkerArtwork(trimmed)
        }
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

    private suspend fun fetchChannelMarkerArtwork(markerPath: String): Either<MiruError, ArtworkData> {
        val channelId = markerPath.removePrefix(CHANNEL_LOGO_MARKER_PREFIX).trim()
        if (!isValidChannelId(channelId)) {
            return MiruError
                .ValidationError(
                    message = "Unsupported Dispatcharr artwork path",
                    fieldErrors = mapOf("path" to "invalid Dispatcharr channel logo identifier"),
                ).left()
        }
        val cachedLogoId = resolveCachedLogoId(channelId)
        val resolvedLogoId =
            if (cachedLogoId != null) {
                cachedLogoId
            } else {
                val channelsByUuid =
                    loadChannelsCachedStrict().fold(
                        ifLeft = { return it.left() },
                        ifRight = { it },
                    )
                extractChannelLogoId(channelsByUuid[channelId]) ?: observedStatusLogoId(channelId)
            }
        if (resolvedLogoId == null) {
            return MiruError.NotFound("Artwork", markerPath).left()
        }
        val canonicalPath = "/api/channels/logos/$resolvedLogoId/cache"
        return authSession.getBytes(canonicalPath, resourceHint = canonicalPath)
    }

    private fun recordObservedStatusLogos(channels: List<DispatcharrChannelStatusDto>) {
        synchronized(observedStatusLogoIdsLock) {
            for (ch in channels) {
                val cid = ch.channelId.trim()
                val lid = ch.logoId
                if (cid.isNotEmpty() && lid != null && lid > 0) {
                    observedStatusLogoIds[cid] = lid
                }
            }
        }
    }

    private fun observedStatusLogoId(channelId: String): Int? =
        synchronized(observedStatusLogoIdsLock) { observedStatusLogoIds[channelId] }?.takeIf { it > 0 }

    private fun resolveCachedLogoId(channelId: String): Int? =
        extractChannelLogoId(cachedChannels?.byUuid?.get(channelId)) ?: observedStatusLogoId(channelId)

    private fun extractChannelLogoId(channel: DispatcharrChannelDto?): Int? =
        (channel?.effectiveLogoId ?: channel?.logoId)?.takeIf { it > 0 }

    private fun isValidChannelId(channelId: String): Boolean =
        channelId.isNotEmpty() && ".." !in channelId && SAFE_CHANNEL_ID_REGEX.matches(channelId)

    private suspend fun loadChannelsCached(): Map<String, DispatcharrChannelDto> =
        loadChannelsCachedStrict().fold(
            ifLeft = { cachedChannels?.byUuid.orEmpty() },
            ifRight = { it },
        )

    private suspend fun loadChannelsCachedStrict(): Either<MiruError, Map<String, DispatcharrChannelDto>> {
        val nowMs = clock()
        cachedChannels?.let { cached ->
            if (nowMs - cached.cachedAtMs < CHANNEL_CACHE_TTL_MS) {
                return cached.byUuid.right()
            }
        }
        return channelCacheMutex.withLock {
            val current = cachedChannels
            val lockedNow = clock()
            if (current != null && lockedNow - current.cachedAtMs < CHANNEL_CACHE_TTL_MS) {
                return@withLock current.byUuid.right()
            }
            val collected = LinkedHashMap<String, DispatcharrChannelDto>()
            val visitedPaths = LinkedHashSet<String>()
            var nextPath: String? = CHANNELS_PATH
            var pagesFetched = 0

            while (nextPath != null && pagesFetched < MAX_CHANNEL_PAGES && visitedPaths.add(nextPath)) {
                val raw =
                    authSession.getJson(nextPath, resourceHint = "channels").fold(
                        ifLeft = { err ->
                            logger.debug("Dispatcharr channel metadata lookup failed (continuing fail-open): {}", err.message)
                            return@withLock err.left()
                        },
                        ifRight = { it },
                    )
                val page =
                    decodeChannelPage(raw).fold(
                        ifLeft = { err ->
                            logger.warn("Dispatcharr channel metadata decode failed (retaining prior cache): {}", err.message)
                            return@withLock err.left()
                        },
                        ifRight = { it },
                    )
                for (ch in page.channels) {
                    val uuid = ch.uuid?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                    collected[uuid] = ch
                }
                pagesFetched++
                nextPath = resolveSameOriginNextPath(page.next)
            }

            val byUuid = collected.toMap()
            cachedChannels = CachedChannels(byUuid = byUuid, cachedAtMs = lockedNow)
            byUuid.right()
        }
    }

    private fun resolveSameOriginNextPath(rawNext: String?): String? {
        val trimmed = rawNext?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val hasControlChar = trimmed.any { it.code < ASCII_SPACE || it.code == ASCII_DEL }
        if (hasControlChar || ".." in trimmed || '\\' in trimmed) {
            return null
        }
        if (trimmed.startsWith("?")) {
            return "$CHANNELS_PATH$trimmed"
        }
        if (trimmed.startsWith("/") && !trimmed.startsWith("//")) {
            val pathPart = trimmed.substringBefore('?')
            val queryPart = trimmed.substringAfter('?', "").takeIf { it.isNotEmpty() }?.let { "?$it" }.orEmpty()
            val stripped = stripBaseSubpath(pathPart) ?: return null
            return "$stripped$queryPart"
        }
        val expectedOrigin = ServerOrigin.fromHttpUrl(authSession.normalizedBaseUrl) ?: return null
        val nextOrigin = ServerOrigin.fromHttpUrl(trimmed)
        if (nextOrigin == null || nextOrigin != expectedOrigin) {
            logger.warn("Ignoring Dispatcharr channels pagination link outside configured origin")
            return null
        }
        val uri = Either.catch { URI(trimmed) }.getOrNull() ?: return null
        val rawPath = uri.rawPath?.takeIf { it.startsWith("/") } ?: return null
        val rawQuery = uri.rawQuery?.takeIf { it.isNotEmpty() }?.let { "?$it" }.orEmpty()
        val stripped = stripBaseSubpath(rawPath) ?: return null
        return "$stripped$rawQuery"
    }

    private fun stripBaseSubpath(rawPath: String): String? {
        if (baseSubpath.isEmpty()) return rawPath
        return when {
            rawPath == baseSubpath -> "/"
            rawPath.startsWith("$baseSubpath/") -> rawPath.removePrefix(baseSubpath)
            else -> null
        }
    }

    private suspend fun loadCurrentProgramsCached(channelUuids: List<String>): Map<String, DispatcharrCurrentProgramDto> {
        val nowMs = clock()
        val resolved = HashMap<String, DispatcharrCurrentProgramDto>(channelUuids.size)
        val staleUuids = ArrayList<String>()

        epgCacheMutex.withLock {
            for (uuid in channelUuids) {
                val entry = epgCache[uuid]
                if (entry != null && entry.isFresh(nowMs)) {
                    entry.program?.let { resolved[uuid] = it }
                } else {
                    staleUuids += uuid
                }
            }
        }
        if (staleUuids.isEmpty()) return resolved

        val payload = DispatcharrJson.encodeToString(DispatcharrCurrentProgramsRequestDto(channelUuids = staleUuids))
        val fetched =
            authSession.postJson("/api/epg/current-programs/", payload, resourceHint = "epg current programs").fold(
                ifLeft = { err ->
                    logger.debug("Dispatcharr EPG lookup failed (continuing fail-open): {}", err.message)
                    collectFailOpenPrograms(staleUuids, nowMs, resolved)
                    return resolved
                },
                ifRight = { raw ->
                    Either.catch { DispatcharrJson.decodeFromString<List<DispatcharrCurrentProgramDto>>(raw) }.fold(
                        ifLeft = { err ->
                            logger.warn(
                                "Dispatcharr EPG response decode failed (retaining unexpired cache): {}",
                                authSession.sanitize(err.message ?: err::class.simpleName.orEmpty()),
                            )
                            collectFailOpenPrograms(staleUuids, nowMs, resolved)
                            return resolved
                        },
                        ifRight = { it },
                    )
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
                val endTimeMs = DispatcharrMapper.parseIsoEpochMillis(prog?.endTime)
                epgCache[uuid] = CachedEpgEntry(program = prog, cachedAtMs = updatedAtMs, endTimeMs = endTimeMs)
                if (prog != null) {
                    resolved[uuid] = prog
                }
            }
        }
        return resolved
    }

    private suspend fun collectFailOpenPrograms(
        uuids: List<String>,
        nowMs: Long,
        target: MutableMap<String, DispatcharrCurrentProgramDto>,
    ) {
        epgCacheMutex.withLock {
            for (uuid in uuids) {
                val entry = epgCache[uuid] ?: continue
                if (entry.isUsableFailOpen(nowMs)) {
                    entry.program?.let { target[uuid] = it }
                } else {
                    epgCache.remove(uuid)
                }
            }
        }
    }

    private fun decodeProxyStatus(raw: String): Either<MiruError, DispatcharrProxyStatusResponseDto> =
        Either
            .catch { DispatcharrJson.decodeFromString<DispatcharrProxyStatusResponseDto>(raw) }
            .mapLeft {
                MiruError.UpstreamUnavailable(
                    provider = PROVIDER_NAME,
                    message = "Failed to decode Dispatcharr proxy status response.",
                )
            }

    private fun decodeChannelPage(raw: String): Either<MiruError, ChannelPage> {
        val element =
            Either.catch { DispatcharrJson.parseToJsonElement(raw) }.fold(
                ifLeft = {
                    return MiruError
                        .UpstreamUnavailable(
                            provider = PROVIDER_NAME,
                            message = "Failed to parse Dispatcharr channels response.",
                        ).left()
                },
                ifRight = { it },
            )
        return when (element) {
            is JsonArray ->
                Either
                    .catch {
                        ChannelPage(
                            channels = DispatcharrJson.decodeFromString<List<DispatcharrChannelDto>>(raw),
                            next = null,
                        )
                    }.mapLeft {
                        MiruError.UpstreamUnavailable(
                            provider = PROVIDER_NAME,
                            message = "Failed to decode Dispatcharr channel array response.",
                        )
                    }

            is JsonObject ->
                Either
                    .catch {
                        val page = DispatcharrJson.decodeFromString<DispatcharrPaginatedChannelsDto>(raw)
                        ChannelPage(channels = page.results, next = page.next)
                    }.mapLeft {
                        MiruError.UpstreamUnavailable(
                            provider = PROVIDER_NAME,
                            message = "Failed to decode Dispatcharr paginated channels response.",
                        )
                    }

            else ->
                MiruError
                    .UpstreamUnavailable(
                        provider = PROVIDER_NAME,
                        message = "Unexpected JSON type in Dispatcharr channels response.",
                    ).left()
        }
    }

    companion object {
        const val PROVIDER_NAME = MediaServerProviderCatalog.DISPATCHARR
    }
}
