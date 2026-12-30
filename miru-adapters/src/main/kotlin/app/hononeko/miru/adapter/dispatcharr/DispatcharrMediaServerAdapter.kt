package app.hononeko.miru.adapter.dispatcharr

import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.MediaServerEvent
import app.hononeko.miru.adapter.MediaServerProviderCatalog
import app.hononeko.miru.adapter.MediaUser
import app.hononeko.miru.adapter.MediaUserRoster
import app.hononeko.miru.adapter.RealtimeEventSource
import app.hononeko.miru.adapter.ServerCredentials
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.adapter.SessionControlCapability
import app.hononeko.miru.adapter.UserRosterCapability
import app.hononeko.miru.adapter.http.ServerOrigin
import app.hononeko.miru.domain.BoundedTtlCache
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.left
import arrow.core.raise.either
import arrow.core.right
import io.ktor.client.HttpClient
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import org.slf4j.LoggerFactory
import java.net.URI

private const val CHANNEL_CACHE_TTL_MS = 5L * 60L * 1_000L
private const val USER_CACHE_TTL_MS = 5L * 60L * 1_000L
private const val USER_MISS_REFRESH_COOLDOWN_MS = 30L * 1_000L
private const val MAX_CHANNEL_PAGES = 50
private const val MAX_USER_PAGES = 50
private const val MAX_OBSERVED_STATUS_LOGO_IDS = 2_048
private const val EPG_CACHE_TTL_MS = 60L * 1_000L
private const val EPG_FAIL_OPEN_MAX_AGE_MS = 5L * 60L * 1_000L
private const val MAX_EPG_CACHE_ENTRIES = 1_024
private const val LRU_INITIAL_CAPACITY = 64
private const val CHANNELS_PATH = "/api/channels/channels/"
private const val USERS_PATH = "/api/accounts/users/"
private const val CHANNEL_LOGO_MARKER_PREFIX = "dispatcharr-channel-logo:"
private const val MAX_SESSION_ID_LENGTH = 256
private const val MAX_TERMINATION_REASON_LENGTH = 500
private const val ASCII_SPACE = 0x20
private const val ASCII_DEL = 0x7F
private val SAFE_LOGO_PATH_REGEX = Regex("""^/api/channels/logos/(\d+)/cache/?$""")
private val SAFE_VOD_LOGO_PATH_REGEX = Regex("""^/api/vod/vodlogos/(\d+)/cache/?$""")
private val SAFE_CHANNEL_ID_REGEX = Regex("""^[A-Za-z0-9._-]+$""")

/**
 * [MediaServerAdapter] for Dispatcharr Live TV proxy instances (`ENABLE_LIVE_TV=true`).
 *
 * - Authenticates via Personal API Key (`X-API-Key`) or JWT (`/api/accounts/token/` + refresh) with
 *   JWT-gated `/ws/` real-time invalidation cues.
 * - Exposes [UserRosterCapability] via `GET /api/accounts/users/` (non-secret projection only) and
 *   [SessionControlCapability] via `POST /proxy/ts/stop_client/{channel_id}` (live),
 *   `POST /proxy/vod/stop_client/` (VOD), and `POST /proxy/catchup/stop_client/` (catch-up).
 * - Polls combined `GET /proxy/stats/` (live TV, VOD movies/episodes, catch-up/timeshift) with
 *   sticky fallback to legacy `GET /proxy/ts/status` when `/proxy/stats/` returns `404` or Django's
 *   SPA HTML catch-all, skips non-UUID web UI stream-preview workers, attributes authenticated clients
 *   (`user_id > 0`) via short-TTL cached user profiles while keeping unauthenticated M3U/HDHR clients
 *   as app-keyed synthetic viewers, and enriches active channels with short-TTL cached
 *   `/api/channels/channels/` metadata and fail-open `POST /api/epg/current-programs/` lookups.
 * - Restricts `fetchArtwork` strictly to same-origin `/api/channels/logos/{id}/cache` paths or lazy
 *   `dispatcharr-channel-logo:{channelId}` markers resolved through [loadChannelsCachedStrict] under
 *   [app.hononeko.miru.adapter.http.ServerOriginGuard] with redirects disabled.
 *
 * Note: Dispatcharr's upstream `/proxy/ts/status` endpoint caps `clients` at 10 entries per channel.
 */
class DispatcharrMediaServerAdapter(
    private val authSession: DispatcharrAuthSession,
    private val clock: () -> Long = System::currentTimeMillis,
    private val stableMachineId: String? = null,
    private val eventSource: Flow<MediaServerEvent> = emptyFlow(),
) : MediaServerAdapter,
    UserRosterCapability,
    SessionControlCapability {
    constructor(
        baseUrl: String,
        credentials: ServerCredentials,
        httpClient: HttpClient =
            createDispatcharrHttpClient(
                allowedOrigins = dispatcharrAllowedOrigins(baseUrl),
            ),
        clock: () -> Long = System::currentTimeMillis,
        stableMachineId: String? = null,
        eventSource: Flow<MediaServerEvent> = emptyFlow(),
    ) : this(
        authSession = DispatcharrAuthSession(baseUrl = baseUrl, credentials = credentials, httpClient = httpClient),
        clock = clock,
        stableMachineId = stableMachineId,
        eventSource = eventSource,
    )

    private data class CachedChannels(
        val byUuid: Map<String, DispatcharrChannelDto>,
        val cachedAtMs: Long,
    )

    private data class ChannelPage(
        val channels: List<DispatcharrChannelDto>,
        val next: String?,
    )

    private data class CachedUsers(
        val byExternalId: Map<String, MediaUser>,
        val cachedAtMs: Long,
    )

    private data class UserPage(
        val users: List<DispatcharrUserDto>,
        val next: String?,
    )

    private data class LoadedUsers(
        val users: List<MediaUser>,
        val byExternalId: Map<String, MediaUser>,
        val complete: Boolean,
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
    private val userCacheMutex = Mutex()
    private val baseSubpath: String =
        Either
            .catch { URI(authSession.normalizedBaseUrl).rawPath }
            .getOrNull()
            ?.trimEnd('/')
            .orEmpty()

    @Volatile
    private var cachedChannels: CachedChannels? = null

    @Volatile
    private var cachedUsers: CachedUsers? = null

    @Volatile
    private var lastUserMissRefreshAtMs: Long? = null

    @Volatile
    private var combinedStatsUnsupported: Boolean = false

    private val jwtRealtimeSource = RealtimeEventSource { eventSource }
    private val enrichmentClient = DispatcharrEnrichmentClient(authSession = authSession, clock = clock)

    private val observedStatusLogoIds =
        BoundedTtlCache<String, Int>(
            maxEntries = MAX_OBSERVED_STATUS_LOGO_IDS,
            initialCapacity = LRU_INITIAL_CAPACITY,
        )
    private val observedVodLogoIds =
        BoundedTtlCache<String, Int>(
            maxEntries = MAX_OBSERVED_STATUS_LOGO_IDS,
            initialCapacity = LRU_INITIAL_CAPACITY,
        )
    private val epgCache =
        BoundedTtlCache<String, CachedEpgEntry>(
            maxEntries = MAX_EPG_CACHE_ENTRIES,
            clock = clock,
            initialCapacity = LRU_INITIAL_CAPACITY,
        )

    override val serverType: String = PROVIDER_NAME
    override val declaredCapabilities: MediaServerCapabilities = DispatcharrMediaServerProvider.CAPABILITIES

    override val realtimeEvents: RealtimeEventSource?
        get() = if (authSession.isJwtAuth) jwtRealtimeSource else null

    override suspend fun checkHealth(): Either<MiruError, ServerIdentity> =
        either {
            // /api/core/version/ is AllowAny upstream; probe authenticated admin /proxy/ts/status first
            // to prove valid credentials and admin permissions.
            val statusJson = authSession.getJson("/proxy/ts/status", resourceHint = "proxy status").bind()
            decodeProxyStatus(statusJson).map {}.bind()

            val versionDto =
                authSession
                    .getPublicJson("/api/core/version/")
                    .getOrNull()
                    ?.let { raw -> Either.catch { DispatcharrJson.decodeFromString<DispatcharrVersionDto>(raw) }.getOrNull() }
            val version =
                versionDto
                    ?.version
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: "unknown"
            val upstreamInstanceId =
                versionDto?.serverId?.trim()?.takeIf { it.isNotEmpty() }
                    ?: versionDto?.instanceId?.trim()?.takeIf { it.isNotEmpty() }

            ServerIdentity(
                machineIdentifier =
                    DispatcharrMapper.resolveMachineId(
                        upstreamInstanceId = upstreamInstanceId,
                        stableMachineId = stableMachineId,
                        normalizedBaseUrl = authSession.normalizedBaseUrl,
                    ),
                friendlyName = DispatcharrMediaServerProvider.DISPLAY_NAME,
                version = version,
                platform = DispatcharrMediaServerProvider.DISPLAY_NAME,
            )
        }

    override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> =
        either {
            val combined = fetchCombinedOrLegacyStatus().bind()
            val liveStatus = combined.live ?: DispatcharrProxyStatusResponseDto()
            val vodStats = combined.vod ?: DispatcharrVodStatsResponseDto()
            val catchupStats = combined.catchup ?: DispatcharrTimeshiftStatsResponseDto()

            val nonPreviewChannels =
                liveStatus.channels.filterNot { DispatcharrMapper.isPreviewWorkerId(it.channelId) }
            recordObservedStatusLogos(nonPreviewChannels)
            recordObservedCatchupLogos(catchupStats.timeshiftSessions)

            val activeLiveChannels =
                nonPreviewChannels.filter { ch ->
                    ch.clients.isNotEmpty() && ch.channelId.trim().isNotEmpty()
                }
            val activeLiveChannelUuids = activeLiveChannels.map { it.channelId.trim() }.distinct()
            val hasCatchup = catchupStats.timeshiftSessions.any { it.connections.isNotEmpty() }
            val hasVod = vodStats.vodConnections.any { it.connections.isNotEmpty() }
            if (activeLiveChannelUuids.isEmpty() && !hasCatchup && !hasVod) {
                return@either emptyList()
            }

            val referencedUserIds = collectReferencedUserIds(activeLiveChannels, vodStats, catchupStats)
            val channelsByUuid =
                if (activeLiveChannelUuids.isNotEmpty() || hasCatchup) loadChannelsCached() else emptyMap()
            val programsByUuid =
                if (activeLiveChannelUuids.isNotEmpty()) loadCurrentProgramsCached(activeLiveChannelUuids) else emptyMap()
            val catchupProgramsBySessionId =
                if (hasCatchup) enrichmentClient.loadCatchupPrograms(catchupStats.timeshiftSessions, channelsByUuid) else emptyMap()
            val vodLogoIdsByUrl =
                if (hasVod) enrichmentClient.loadVodLogoIds(vodStats) else emptyMap()
            val usersByExternalId =
                if (referencedUserIds.isEmpty()) emptyMap() else loadUsersForAttribution(referencedUserIds)

            val nowMs = clock()
            val liveSnapshots =
                DispatcharrMapper.mapActiveSessions(
                    status = liveStatus.copy(channels = nonPreviewChannels),
                    channelsByUuid = channelsByUuid,
                    currentProgramsByUuid = programsByUuid,
                    usersByExternalId = usersByExternalId,
                    nowMs = nowMs,
                )
            val vodSnapshots =
                DispatcharrMapper.mapVodSessions(
                    vod = vodStats,
                    usersByExternalId = usersByExternalId,
                    vodLogoIdsByUrl = vodLogoIdsByUrl,
                )
            recordObservedVodLogos(vodSnapshots)
            val catchupSnapshots =
                DispatcharrMapper.mapCatchupSessions(
                    catchup = catchupStats,
                    channelsByUuid = channelsByUuid,
                    usersByExternalId = usersByExternalId,
                    catchupProgramsBySessionId = catchupProgramsBySessionId,
                    nowMs = nowMs,
                )
            liveSnapshots + vodSnapshots + catchupSnapshots
        }

    private suspend fun fetchCombinedOrLegacyStatus(): Either<MiruError, DispatcharrCombinedStatsResponseDto> =
        either {
            var fallbackFromNonCombinedResponse = false
            if (!combinedStatsUnsupported) {
                when (val combinedRes = authSession.getJson("/proxy/stats/", resourceHint = "combined proxy stats")) {
                    is Either.Right -> {
                        val decoded = decodeCombinedStats(combinedRes.value)
                        if (decoded is Either.Right) {
                            return@either decoded.value
                        }
                        // Pre-/proxy/stats/ Dispatcharr servers match Django's React SPA catch-all
                        // and return 200 OK HTML (index.html) instead of 404.
                        fallbackFromNonCombinedResponse = true
                    }

                    is Either.Left -> {
                        if (combinedRes.value is MiruError.NotFound) {
                            combinedStatsUnsupported = true
                        } else {
                            raise(combinedRes.value)
                        }
                    }
                }
            }
            val statusJson = authSession.getJson("/proxy/ts/status", resourceHint = "proxy status").bind()
            val live = decodeProxyStatus(statusJson).bind()
            if (fallbackFromNonCombinedResponse) {
                combinedStatsUnsupported = true
            }
            DispatcharrCombinedStatsResponseDto(live = live)
        }

    private fun collectReferencedUserIds(
        activeLiveChannels: List<DispatcharrChannelStatusDto>,
        vodStats: DispatcharrVodStatsResponseDto,
        catchupStats: DispatcharrTimeshiftStatsResponseDto,
    ): Set<String> {
        val ids = LinkedHashSet<String>()
        for (channel in activeLiveChannels) {
            for (client in channel.clients) {
                DispatcharrMapper.normalizePositiveUserId(client.userId?.contentOrNull)?.let(ids::add)
            }
        }
        for (group in vodStats.vodConnections) {
            for (conn in group.connections) {
                DispatcharrMapper.normalizePositiveUserId(conn.userId?.contentOrNull)?.let(ids::add)
            }
        }
        for (session in catchupStats.timeshiftSessions) {
            for (conn in session.connections) {
                DispatcharrMapper.normalizePositiveUserId(conn.userId?.contentOrNull)?.let(ids::add)
            }
        }
        return ids
    }

    private fun recordObservedCatchupLogos(sessions: List<DispatcharrTimeshiftSessionDto>) {
        for (session in sessions) {
            val lid = session.logoId
            if (lid == null || lid <= 0) continue
            val cid =
                session.channelUuid?.trim()?.takeIf { it.isNotEmpty() }
                    ?: session.channelId?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                    ?: continue
            observedStatusLogoIds.put(cid, lid)
        }
    }

    override suspend fun fetchUsers(): Either<MiruError, List<MediaUser>> =
        loadUsersStrict().map { it.users }

    override suspend fun fetchUserRoster(): Either<MiruError, MediaUserRoster> =
        loadUsersStrict().map { loaded ->
            MediaUserRoster(
                users = loaded.users,
                complete = loaded.complete,
            )
        }

    override suspend fun terminateSession(
        sessionId: String,
        reason: String,
    ): Either<MiruError, Unit> {
        val trimmedSessionId = sessionId.trim()
        val hasControlChar = sessionId.any { it.code < ASCII_SPACE || it.code == ASCII_DEL }
        if (trimmedSessionId.isEmpty() || trimmedSessionId.length > MAX_SESSION_ID_LENGTH || hasControlChar) {
            return MiruError
                .ValidationError(
                    message = "Invalid Dispatcharr session identifier",
                    fieldErrors = mapOf("sessionId" to "must be 1..$MAX_SESSION_ID_LENGTH characters without control characters"),
                ).left()
        }
        val trimmedReason = reason.trim()
        if (
            trimmedReason.length > MAX_TERMINATION_REASON_LENGTH ||
            reason.any { it.code < ASCII_SPACE || it.code == ASCII_DEL }
        ) {
            return MiruError
                .ValidationError(
                    message = "Invalid termination reason",
                    fieldErrors = mapOf("reason" to "must be at most $MAX_TERMINATION_REASON_LENGTH characters without control characters"),
                ).left()
        }
        val target =
            DispatcharrMapper.parseSessionTarget(trimmedSessionId)
                ?: return MiruError
                    .ValidationError(
                        message = "Invalid Dispatcharr session identifier",
                        fieldErrors =
                            mapOf(
                                "sessionId" to
                                    "must be formatted as <channelId>:<clientId>, vod:<clientId>, or catchup:<sessionId>",
                            ),
                    ).left()
        return when (target) {
            is DispatcharrSessionTarget.Live -> {
                val payload = DispatcharrJson.encodeToString(DispatcharrStopClientRequestDto(clientId = target.clientId))
                authSession
                    .postJson(
                        path = "/proxy/ts/stop_client/${target.channelId}",
                        jsonBody = payload,
                        resourceHint = "stop client",
                    ).map {}
            }

            is DispatcharrSessionTarget.Vod -> {
                val payload = DispatcharrJson.encodeToString(DispatcharrStopClientRequestDto(clientId = target.clientId))
                authSession
                    .postJson(
                        path = "/proxy/vod/stop_client/",
                        jsonBody = payload,
                        resourceHint = "stop vod client",
                    ).map {}
            }

            is DispatcharrSessionTarget.Catchup -> {
                val payload = DispatcharrJson.encodeToString(DispatcharrStopSessionRequestDto(sessionId = target.sessionId))
                authSession
                    .postJson(
                        path = "/proxy/catchup/stop_client/",
                        jsonBody = payload,
                        resourceHint = "stop catchup session",
                    ).map {}
            }
        }
    }

    override fun mediaArtworkPath(
        ratingKey: String,
        isBackdrop: Boolean,
    ): String? {
        if (isBackdrop) return null
        val trimmedKey = ratingKey.trim()
        if (trimmedKey.startsWith("vodlogo:")) {
            val logoId = trimmedKey.removePrefix("vodlogo:").toIntOrNull()?.takeIf { it > 0 } ?: return null
            return DispatcharrMapper.vodLogoArtworkPath(logoId)
        }
        if (trimmedKey.startsWith("channellogo:")) {
            val logoId = trimmedKey.removePrefix("channellogo:").toIntOrNull()?.takeIf { it > 0 } ?: return null
            return DispatcharrMapper.logoArtworkPath(logoId)
        }
        val channelId = DispatcharrMapper.parseChannelIdFromRatingKey(trimmedKey)
        if (channelId != null) {
            resolveCachedLogoId(channelId)?.let { return DispatcharrMapper.logoArtworkPath(it) }
            if (!isValidChannelId(channelId)) return null
            return "$CHANNEL_LOGO_MARKER_PREFIX$channelId"
        }
        val vodLogoId = observedVodLogoIds.get(trimmedKey)?.takeIf { it > 0 } ?: return null
        return DispatcharrMapper.vodLogoArtworkPath(vodLogoId)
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
        val channelMatch = SAFE_LOGO_PATH_REGEX.matchEntire(trimmed)
        if (channelMatch != null) {
            val canonicalPath = "/api/channels/logos/${channelMatch.groupValues[1]}/cache"
            return authSession.getBytes(canonicalPath, resourceHint = canonicalPath)
        }
        val vodMatch = SAFE_VOD_LOGO_PATH_REGEX.matchEntire(trimmed)
        if (vodMatch != null) {
            val canonicalPath = "/api/vod/vodlogos/${vodMatch.groupValues[1]}/cache"
            return authSession.getBytes(canonicalPath, resourceHint = canonicalPath)
        }
        return MiruError
            .ValidationError(
                message = "Unsupported Dispatcharr artwork path",
                fieldErrors = mapOf("path" to "must match /api/channels/logos/{id}/cache or /api/vod/vodlogos/{id}/cache"),
            ).left()
    }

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
        for (ch in channels) {
            val cid = ch.channelId.trim()
            val lid = ch.logoId
            if (cid.isNotEmpty() && lid != null && lid > 0) {
                observedStatusLogoIds.put(cid, lid)
            }
        }
    }

    private fun recordObservedVodLogos(vodSnapshots: List<ActiveStreamSnapshot>) {
        for (snapshot in vodSnapshots) {
            val path = snapshot.media.thumbPath?.trim() ?: continue
            val logoId = SAFE_VOD_LOGO_PATH_REGEX.matchEntire(path)?.groupValues?.get(1)?.toIntOrNull() ?: continue
            if (logoId > 0) {
                observedVodLogoIds.put(snapshot.media.ratingKey, logoId)
            }
        }
    }

    private fun observedStatusLogoId(channelId: String): Int? =
        observedStatusLogoIds.get(channelId)?.takeIf { it > 0 }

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
                nextPath = resolveSameOriginNextPath(page.next, basePath = CHANNELS_PATH)
            }

            val byUuid = collected.toMap()
            cachedChannels = CachedChannels(byUuid = byUuid, cachedAtMs = lockedNow)
            byUuid.right()
        }
    }

    private suspend fun loadUsersForAttribution(referencedUserIds: Set<String>): Map<String, MediaUser> {
        val nowMs = clock()
        val current = cachedUsers
        if (current != null && nowMs - current.cachedAtMs < USER_CACHE_TTL_MS) {
            val allKnown = referencedUserIds.all { it in current.byExternalId }
            val lastMiss = lastUserMissRefreshAtMs
            val inMissCooldown = lastMiss != null && nowMs - lastMiss < USER_MISS_REFRESH_COOLDOWN_MS
            if (allKnown || inMissCooldown) {
                return current.byExternalId
            }
            lastUserMissRefreshAtMs = nowMs
        }
        return loadUsersStrict().fold(
            ifLeft = { err ->
                logger.debug("Dispatcharr user lookup failed during active-session attribution (continuing fail-open): {}", err.message)
                cachedUsers?.byExternalId.orEmpty()
            },
            ifRight = { it.byExternalId },
        )
    }

    private suspend fun loadUsersStrict(): Either<MiruError, LoadedUsers> =
        userCacheMutex.withLock {
            val lockedNow = clock()
            val collected = LinkedHashMap<String, MediaUser>()
            val visitedPaths = LinkedHashSet<String>()
            var nextPath: String? = USERS_PATH
            var pagesFetched = 0

            while (nextPath != null && pagesFetched < MAX_USER_PAGES && visitedPaths.add(nextPath)) {
                val raw =
                    authSession.getJson(nextPath, resourceHint = "users").fold(
                        ifLeft = { err -> return@withLock err.left() },
                        ifRight = { it },
                    )
                val page =
                    decodeUserPage(raw).fold(
                        ifLeft = { err -> return@withLock err.left() },
                        ifRight = { it },
                    )
                for (dto in page.users) {
                    val user = DispatcharrMapper.mapUser(dto) ?: continue
                    collected[user.externalId] = user
                }
                pagesFetched++
                nextPath = resolveSameOriginNextPath(page.next, basePath = USERS_PATH)
            }

            val complete = nextPath == null
            val byExternalId = collected.toMap()
            cachedUsers = CachedUsers(byExternalId = byExternalId, cachedAtMs = lockedNow)
            LoadedUsers(
                users = byExternalId.values.toList(),
                byExternalId = byExternalId,
                complete = complete,
            ).right()
        }

    private fun resolveSameOriginNextPath(
        rawNext: String?,
        basePath: String,
    ): String? {
        val trimmed = rawNext?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val hasControlChar = trimmed.any { it.code < ASCII_SPACE || it.code == ASCII_DEL }
        if (hasControlChar || ".." in trimmed || '\\' in trimmed) {
            return null
        }
        if (trimmed.startsWith("?")) {
            return "$basePath$trimmed"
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

        val cachedEntries = epgCache.getAll(channelUuids)
        for (uuid in channelUuids) {
            val entry = cachedEntries[uuid]
            if (entry != null && entry.isFresh(nowMs)) {
                entry.program?.let { resolved[uuid] = it }
            } else {
                staleUuids += uuid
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
        for (uuid in staleUuids) {
            val prog = fetchedByUuid[uuid]
            val endTimeMs = DispatcharrMapper.parseIsoEpochMillis(prog?.endTime)
            epgCache.put(uuid, CachedEpgEntry(program = prog, cachedAtMs = updatedAtMs, endTimeMs = endTimeMs))
            if (prog != null) {
                resolved[uuid] = prog
            }
        }
        return resolved
    }

    private fun collectFailOpenPrograms(
        uuids: List<String>,
        nowMs: Long,
        target: MutableMap<String, DispatcharrCurrentProgramDto>,
    ) {
        val cached = epgCache.getAll(uuids)
        for (uuid in uuids) {
            val entry = cached[uuid] ?: continue
            if (entry.isUsableFailOpen(nowMs)) {
                entry.program?.let { target[uuid] = it }
            } else {
                epgCache.remove(uuid)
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

    private fun decodeCombinedStats(raw: String): Either<MiruError, DispatcharrCombinedStatsResponseDto> {
        val element =
            Either.catch { DispatcharrJson.parseToJsonElement(raw) }.getOrNull() as? JsonObject
                ?: return MiruError
                    .UpstreamUnavailable(
                        provider = PROVIDER_NAME,
                        message = "Failed to decode Dispatcharr combined proxy stats response.",
                    ).left()
        val hasCombinedKey = "live" in element || "vod" in element || "catchup" in element
        if (!hasCombinedKey) {
            return MiruError
                .UpstreamUnavailable(
                    provider = PROVIDER_NAME,
                    message = "Unexpected JSON object in Dispatcharr combined proxy stats response.",
                ).left()
        }
        return Either
            .catch { DispatcharrJson.decodeFromString<DispatcharrCombinedStatsResponseDto>(raw) }
            .mapLeft {
                MiruError.UpstreamUnavailable(
                    provider = PROVIDER_NAME,
                    message = "Failed to decode Dispatcharr combined proxy stats response.",
                )
            }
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

    private fun decodeUserPage(raw: String): Either<MiruError, UserPage> {
        val element =
            Either.catch { DispatcharrJson.parseToJsonElement(raw) }.fold(
                ifLeft = {
                    return MiruError
                        .UpstreamUnavailable(
                            provider = PROVIDER_NAME,
                            message = "Failed to parse Dispatcharr users response.",
                        ).left()
                },
                ifRight = { it },
            )
        return when (element) {
            is JsonArray ->
                Either
                    .catch {
                        UserPage(
                            users = DispatcharrJson.decodeFromString<List<DispatcharrUserDto>>(raw),
                            next = null,
                        )
                    }.mapLeft {
                        MiruError.UpstreamUnavailable(
                            provider = PROVIDER_NAME,
                            message = "Failed to decode Dispatcharr user array response.",
                        )
                    }

            is JsonObject ->
                Either
                    .catch {
                        val page = DispatcharrJson.decodeFromString<DispatcharrPaginatedUsersDto>(raw)
                        UserPage(users = page.results, next = page.next)
                    }.mapLeft {
                        MiruError.UpstreamUnavailable(
                            provider = PROVIDER_NAME,
                            message = "Failed to decode Dispatcharr paginated users response.",
                        )
                    }

            else ->
                MiruError
                    .UpstreamUnavailable(
                        provider = PROVIDER_NAME,
                        message = "Unexpected JSON type in Dispatcharr users response.",
                    ).left()
        }
    }

    companion object {
        const val PROVIDER_NAME = MediaServerProviderCatalog.DISPATCHARR
    }
}
