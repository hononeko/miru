package app.hononeko.miru.analytics.service

import app.hononeko.miru.analytics.cache.StatsCacheEndpoint
import app.hononeko.miru.analytics.cache.StatsCacheKey
import app.hononeko.miru.analytics.cache.StatsHttpResponse
import app.hononeko.miru.analytics.persistence.AnalyticsQueryRepository
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.ViewerIdentity
import app.hononeko.miru.domain.buildThumbUrl
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.port.DatabaseTransactionRunner
import app.hononeko.miru.persistence.model.MovieTargetLookup
import app.hononeko.miru.persistence.model.ShowTargetLookup
import app.hononeko.miru.persistence.model.TopStatRow
import app.hononeko.miru.persistence.model.TopStatsEntity
import app.hononeko.miru.persistence.model.TopStatsQuery
import app.hononeko.miru.persistence.model.TopStatsSortBy
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.MediaGraphReadRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.identity.ViewerIdentityResolver
import app.hononeko.miru.identity.ViewerIdentityResolver.withShownName
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException

private const val DEFAULT_TOP_DAYS = 30
private const val MAX_TOP_DAYS = 36_500
private const val DEFAULT_TOP_LIMIT = 10
private const val MAX_TOP_LIMIT = 10_000
private val CACHEABLE_TOP_LIMITS = setOf(5, 10, 20, 25, 50, 100)
private val CACHEABLE_TOP_DAYS = setOf(0, 1, 7, 30, 90, 365)

data class TopStatsQueryParams(
    val entityRaw: String? = null,
    val sortByRaw: String? = null,
    val daysRaw: String? = null,
    val fromRaw: String? = null,
    val toRaw: String? = null,
    val serverId: String? = null,
    val libraryId: String? = null,
    val userId: String? = null,
    val limitRaw: String? = null,
    val offsetRaw: String? = null,
)

internal data class ValidatedTopStatsParams(
    val entity: TopStatsEntity,
    val sortBy: TopStatsSortBy,
    val days: Int?,
    val fromMs: Long?,
    val toMs: Long?,
    val librarySectionKey: String?,
    val limit: Int,
    val offset: Int,
    val isCacheEligible: Boolean,
)

internal fun validateTopStatsParams(
    params: TopStatsQueryParams,
    nowMs: Long,
): Either<MiruError.ValidationError, ValidatedTopStatsParams> =
    either {
        val fieldErrors = linkedMapOf<String, String>()
        val entity = parseTopEntity(params.entityRaw, fieldErrors)
        val sortBy = parseTopSortBy(params.sortByRaw, fieldErrors)
        if (entity == TopStatsEntity.USERS && sortBy == TopStatsSortBy.UNIQUE_VIEWERS) {
            fieldErrors["sortBy"] = "uniqueViewers is not supported when entity is users"
        }

        val hasDays = !params.daysRaw.isNullOrBlank()
        val hasFrom = !params.fromRaw.isNullOrBlank()
        val hasTo = !params.toRaw.isNullOrBlank()
        if (hasDays && (hasFrom || hasTo)) {
            fieldErrors["days"] = "Cannot combine 'days' with 'from' or 'to'"
        }

        val parsedDays =
            if (hasDays) {
                parseBoundedInt(params.daysRaw, "days", 0, MAX_TOP_DAYS, DEFAULT_TOP_DAYS, fieldErrors)
            } else if (!hasFrom && !hasTo) {
                DEFAULT_TOP_DAYS
            } else {
                null
            }

        val explicitFromMs = parseIsoTimestampMs(params.fromRaw, "from", fieldErrors)
        val explicitToMs = parseIsoTimestampMs(params.toRaw, "to", fieldErrors)
        if (explicitFromMs != null && explicitToMs != null && explicitFromMs > explicitToMs) {
            fieldErrors["to"] = "Must be greater than or equal to 'from'"
        }

        val effectiveFromMs =
            when {
                hasFrom || hasTo -> explicitFromMs
                parsedDays != null && parsedDays > 0 -> nowMs - parsedDays.toLong() * MILLIS_PER_DAY
                else -> null
            }
        val effectiveToMs = if (hasFrom || hasTo) explicitToMs else null

        val limit = parseBoundedInt(params.limitRaw, "limit", 1, MAX_TOP_LIMIT, DEFAULT_TOP_LIMIT, fieldErrors)
        val offset = parseBoundedInt(params.offsetRaw, "offset", 0, Int.MAX_VALUE, 0, fieldErrors)

        ensure(fieldErrors.isEmpty()) {
            MiruError.ValidationError("Invalid top stats query parameters", fieldErrors)
        }

        val resolvedEntity =
            entity ?: raise(MiruError.ValidationError("Invalid top stats query parameters", fieldErrors))
        val isCacheEligible =
            !hasFrom &&
                !hasTo &&
                parsedDays != null &&
                parsedDays in CACHEABLE_TOP_DAYS &&
                offset == 0 &&
                limit in CACHEABLE_TOP_LIMITS

        ValidatedTopStatsParams(
            entity = resolvedEntity,
            sortBy = sortBy,
            days = parsedDays,
            fromMs = effectiveFromMs,
            toMs = effectiveToMs,
            librarySectionKey = normalizeOptionalId(params.libraryId),
            limit = limit,
            offset = offset,
            isCacheEligible = isCacheEligible,
        )
    }

internal suspend fun executeTopStatsEncoded(
    principal: MiruPrincipal,
    params: TopStatsQueryParams,
    scopeSupport: AnalyticsScopeSupport,
    analyticsQueryRepository: AnalyticsQueryRepository,
    userRepository: UserRepository,
    authAccountRepository: AuthAccountRepository?,
    libraryRepository: MediaGraphReadRepository?,
    transactionRunner: DatabaseTransactionRunner,
    clock: () -> Long,
    featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy.NONE,
    capabilitiesForServer: (suspend (String) -> MediaServerCapabilities)? = null,
    mediaServerRepository: MediaServerRepository? = null,
): Either<MiruError, StatsHttpResponse<TopStatsResult>> =
    either {
        val nowMs = clock()
        val validated = validateTopStatsParams(params, nowMs).bind()
        if (validated.entity == TopStatsEntity.CHANNELS && !featurePolicy.isLiveTvEnabled) {
            raise(MiruError.Conflict("Live TV is disabled"))
        }
        if (validated.entity == TopStatsEntity.ARTISTS && !featurePolicy.isMusicEnabled) {
            raise(MiruError.Conflict("Music is disabled"))
        }
        val resolvedServerId = scopeSupport.resolveServerId(params.serverId).bind()
        val scopedUserIds = scopeSupport.resolveScopedStatsUserIds(principal, params.userId).bind()
        val rangeLabel = validated.days?.let { if (it == 0) "all" else "${it}d" } ?: "custom"

        val compute: suspend () -> Either<MiruError, TopStatsResult> = {
            computeTopStats(
                principal = principal,
                validated = validated,
                resolvedServerId = resolvedServerId,
                scopedUserIds = scopedUserIds,
                scopeSupport = scopeSupport,
                analyticsQueryRepository = analyticsQueryRepository,
                userRepository = userRepository,
                authAccountRepository = authAccountRepository,
                libraryRepository = libraryRepository,
                transactionRunner = transactionRunner,
                capabilitiesForServer = capabilitiesForServer,
                mediaServerRepository = mediaServerRepository,
            )
        }

        val days = validated.days
        if (!validated.isCacheEligible || days == null) {
            return@either scopeSupport.runUncachedStatsEncoded(
                endpoint = "top",
                range = rangeLabel,
                compute = compute,
            ).bind()
        }

        scopeSupport
            .cachedStatsEncoded(
                endpoint = "top",
                range = rangeLabel,
                resolveKey = { generation ->
                    StatsCacheKey(
                        generation = generation,
                        endpoint = StatsCacheEndpoint.Top,
                        serverId = resolvedServerId,
                        scopedUserIds = scopedUserIds,
                        viewerId = null,
                        period = rangeLabel,
                        metric = if (validated.sortBy == TopStatsSortBy.DURATION) AnalyticsMetric.DURATION else AnalyticsMetric.PLAYS,
                        utcDay = if (days == 0) null else utcEpochDay(nowMs),
                        variant =
                            buildString {
                                append(validated.entity.code)
                                append(':')
                                append(validated.sortBy.code)
                                append(':')
                                append(validated.librarySectionKey.orEmpty())
                                append(':')
                                append(validated.limit)
                                append(':')
                                append(if (principal.isAdmin()) "admin" else "user")
                            },
                    )
                },
                compute = compute,
            ).bind()
    }

private suspend fun computeTopStats(
    principal: MiruPrincipal,
    validated: ValidatedTopStatsParams,
    resolvedServerId: String?,
    scopedUserIds: Set<String>?,
    scopeSupport: AnalyticsScopeSupport,
    analyticsQueryRepository: AnalyticsQueryRepository,
    userRepository: UserRepository,
    authAccountRepository: AuthAccountRepository?,
    libraryRepository: MediaGraphReadRepository?,
    transactionRunner: DatabaseTransactionRunner,
    capabilitiesForServer: (suspend (String) -> MediaServerCapabilities)? = null,
    mediaServerRepository: MediaServerRepository? = null,
): Either<MiruError, TopStatsResult> =
    either {
        val includeUniqueViewers = principal.isAdmin() && validated.entity != TopStatsEntity.USERS
        val page =
            transactionRunner
                .withReadTransaction("stats_top") {
                    val anonymousServerIds =
                        resolveAnonymousServerIds(
                            resolvedServerId = resolvedServerId,
                            capabilitiesForServer = capabilitiesForServer,
                            mediaServerRepository = mediaServerRepository,
                            userRepository = userRepository,
                        )
                    analyticsQueryRepository
                        .queryTopStats(
                            query =
                                TopStatsQuery(
                                    entity = validated.entity,
                                    sortBy = validated.sortBy,
                                    serverId = resolvedServerId,
                                    librarySectionKey = validated.librarySectionKey,
                                    userIds = scopedUserIds,
                                    fromMs = validated.fromMs,
                                    toMs = validated.toMs,
                                    limit = validated.limit,
                                    offset = validated.offset,
                                    includeUniqueViewers = includeUniqueViewers,
                                ),
                            anonymousServerIds = anonymousServerIds,
                        ).bind()
                }.bind()

        val allowedLiveTargetServerIds =
            if (principal.isAdmin() || resolvedServerId != null) {
                null
            } else if (principal.linkedMediaUserIds.isEmpty()) {
                emptySet()
            } else {
                userRepository
                    .findByIds(principal.linkedMediaUserIds)
                    .bind()
                    .filterNot { it.isDeactivated }
                    .mapTo(HashSet()) { it.serverId }
            }

        val items =
            when (validated.entity) {
                TopStatsEntity.MOVIES ->
                    enrichMovieTopItems(
                        rows = page.items,
                        offset = validated.offset,
                        scopeServerId = resolvedServerId,
                        allowedTargetServerIds = allowedLiveTargetServerIds,
                        scopeSupport = scopeSupport,
                    )
                TopStatsEntity.SHOWS ->
                    enrichShowTopItems(
                        rows = page.items,
                        offset = validated.offset,
                        scopeServerId = resolvedServerId,
                        allowedTargetServerIds = allowedLiveTargetServerIds,
                        scopeSupport = scopeSupport,
                    )
                TopStatsEntity.ARTISTS ->
                    enrichArtistTopItems(page.items, validated.offset, scopeSupport, libraryRepository)
                TopStatsEntity.CHANNELS ->
                    enrichChannelTopItems(page.items, validated.offset)
                TopStatsEntity.USERS ->
                    enrichUserTopItems(page.items, validated.offset, userRepository, authAccountRepository).bind()
            }

        TopStatsResult(
            entity = validated.entity.code,
            sortBy = validated.sortBy.code,
            days = validated.days,
            fromMs = validated.fromMs,
            toMs = validated.toMs,
            limit = validated.limit,
            offset = validated.offset,
            totalCount = page.totalCount,
            hasMore = validated.offset.toLong() + items.size.toLong() < page.totalCount,
            items = items,
        )
    }

private suspend fun enrichMovieTopItems(
    rows: List<TopStatRow>,
    offset: Int,
    scopeServerId: String?,
    allowedTargetServerIds: Set<String>?,
    scopeSupport: AnalyticsScopeSupport,
): List<TopStatsItem> {
    if (rows.isEmpty()) return emptyList()
    val lookups =
        rows.map { row ->
            MovieTargetLookup(
                preferredServerId = row.serverId ?: scopeServerId,
                ratingKey = row.ratingKey.orEmpty(),
                title = row.title,
                year = row.year,
            )
        }
    val targets = scopeSupport.resolveLiveMovieTargets(lookups, scopeServerId)
    val resolvedRows =
        rows.mapIndexed { idx, row ->
            val target =
                targets[lookups[idx]]?.takeIf { candidate ->
                    allowedTargetServerIds == null || candidate.serverId in allowedTargetServerIds
                }
            if (target != null) {
                row.copy(
                    serverId = target.serverId,
                    ratingKey = target.ratingKey,
                    thumbPath = resolvedThumbPath(target, row.thumbPath),
                )
            } else {
                row
            }
        }
    val availability =
        scopeSupport.resolveMediaAvailability(
            resolvedRows.mapNotNullTo(HashSet()) { row ->
                row.ratingKey?.let { key -> row.serverId to key }
            },
        )
    return resolvedRows.mapIndexed { idx, row ->
        val effectiveKey = row.ratingKey
        TopStatsItem(
            rank = offset + idx + 1,
            entityType = "movie",
            ratingKey = effectiveKey,
            title = row.title,
            year = row.year,
            serverId = row.serverId,
            librarySectionKey = row.librarySectionKey,
            thumbUrl = effectiveKey?.let { buildThumbUrl(it, row.thumbPath, row.serverId) },
            mediaAvailable = effectiveKey?.let { availability[row.serverId to it] },
            playCount = row.playCount,
            watchDurationSec = row.watchDurationSec,
            uniqueViewers = row.uniqueViewers,
            lastWatchedAtMs = row.lastWatchedAtMs,
        )
    }
}

private suspend fun enrichShowTopItems(
    rows: List<TopStatRow>,
    offset: Int,
    scopeServerId: String?,
    allowedTargetServerIds: Set<String>?,
    scopeSupport: AnalyticsScopeSupport,
): List<TopStatsItem> {
    if (rows.isEmpty()) return emptyList()
    val lookups =
        rows.map { row ->
            ShowTargetLookup(
                preferredServerId = row.serverId ?: scopeServerId,
                ratingKey = row.ratingKey.orEmpty(),
                title = row.title,
            )
        }
    val targets = scopeSupport.resolveLiveShowTargets(lookups, scopeServerId)
    val resolvedRows =
        rows.mapIndexed { idx, row ->
            val target =
                targets[lookups[idx]]?.takeIf { candidate ->
                    allowedTargetServerIds == null || candidate.serverId in allowedTargetServerIds
                }
            if (target != null) {
                row.copy(
                    serverId = target.serverId,
                    ratingKey = target.ratingKey,
                    thumbPath = resolvedThumbPath(target, row.thumbPath),
                )
            } else {
                row
            }
        }
    val availability =
        scopeSupport.resolveMediaAvailability(
            resolvedRows.mapNotNullTo(HashSet()) { row ->
                row.ratingKey?.let { key -> row.serverId to key }
            },
        )
    return resolvedRows.mapIndexed { idx, row ->
        val effectiveKey = row.ratingKey
        TopStatsItem(
            rank = offset + idx + 1,
            entityType = "show",
            ratingKey = effectiveKey,
            title = row.title,
            serverId = row.serverId,
            librarySectionKey = row.librarySectionKey,
            thumbUrl = effectiveKey?.let { buildThumbUrl(it, row.thumbPath, row.serverId) },
            mediaAvailable = effectiveKey?.let { availability[row.serverId to it] },
            playCount = row.playCount,
            watchDurationSec = row.watchDurationSec,
            uniqueViewers = row.uniqueViewers,
            lastWatchedAtMs = row.lastWatchedAtMs,
        )
    }
}

private fun enrichChannelTopItems(
    rows: List<TopStatRow>,
    offset: Int,
): List<TopStatsItem> =
    rows.mapIndexed { idx, row ->
        val effectiveKey = row.ratingKey
        TopStatsItem(
            rank = offset + idx + 1,
            entityType = "channel",
            ratingKey = effectiveKey,
            title = row.title,
            serverId = row.serverId,
            librarySectionKey = row.librarySectionKey,
            thumbUrl = effectiveKey?.let { buildThumbUrl(it, row.thumbPath, row.serverId) },
            mediaAvailable = null,
            playCount = row.playCount,
            watchDurationSec = row.watchDurationSec,
            uniqueViewers = row.uniqueViewers,
            lastWatchedAtMs = row.lastWatchedAtMs,
        )
    }

private suspend fun enrichArtistTopItems(
    rows: List<TopStatRow>,
    offset: Int,
    scopeSupport: AnalyticsScopeSupport,
    libraryRepository: MediaGraphReadRepository?,
): List<TopStatsItem> {
    if (rows.isEmpty()) return emptyList()
    val trackPairs =
        rows.mapNotNullTo(HashSet()) { row ->
            val server = row.serverId
            val key = row.ratingKey
            if (server != null && key != null) server to key else null
        }
    val artistKeysByTrack =
        if (trackPairs.isNotEmpty()) {
            libraryRepository?.findGrandparentKeysForItems(trackPairs)?.getOrNull().orEmpty()
        } else {
            emptyMap()
        }
    val availability =
        scopeSupport.resolveMediaAvailability(
            rows.mapNotNullTo(HashSet()) { row ->
                val resolvedKey =
                    if (row.serverId != null && row.ratingKey != null) {
                        artistKeysByTrack[row.serverId to row.ratingKey] ?: row.ratingKey
                    } else {
                        row.ratingKey
                    }
                resolvedKey?.let { row.serverId to it }
            },
        )
    return rows.mapIndexed { idx, row ->
        val resolvedKey =
            if (row.serverId != null && row.ratingKey != null) {
                artistKeysByTrack[row.serverId to row.ratingKey] ?: row.ratingKey
            } else {
                row.ratingKey
            }
        TopStatsItem(
            rank = offset + idx + 1,
            entityType = "artist",
            ratingKey = resolvedKey,
            title = row.title,
            serverId = row.serverId,
            librarySectionKey = row.librarySectionKey,
            thumbUrl = resolvedKey?.let { buildThumbUrl(it, row.thumbPath, row.serverId) },
            mediaAvailable = resolvedKey?.let { availability[row.serverId to it] },
            playCount = row.playCount,
            watchDurationSec = row.watchDurationSec,
            uniqueViewers = row.uniqueViewers,
            lastWatchedAtMs = row.lastWatchedAtMs,
        )
    }
}

private suspend fun enrichUserTopItems(
    rows: List<TopStatRow>,
    offset: Int,
    userRepository: UserRepository,
    authAccountRepository: AuthAccountRepository?,
): Either<MiruError, List<TopStatsItem>> =
    either {
        if (rows.isEmpty()) return@either emptyList()
        val mediaUserIds = rows.mapNotNull { it.userId }.distinct()
        val identities =
            ViewerIdentityResolver
                .resolveMediaUserIdentities(
                    userRepository = userRepository,
                    authAccountRepository = authAccountRepository,
                    mediaUserIds = mediaUserIds,
                ).bind()
        rows.mapIndexed { idx, row ->
            val identity = row.userId?.let { identities[it] }
            val user = identity?.user
            val shown = user?.withShownName(identity.displayName)
            val displayName = shown?.shownName ?: identity?.displayName
            val username = user?.username
            TopStatsItem(
                rank = offset + idx + 1,
                entityType = "user",
                title = displayName ?: username ?: row.key,
                serverId = row.serverId,
                userId = row.userId,
                accountId = identity?.accountId,
                externalUserId = user?.externalUserId,
                username = username,
                displayName = displayName,
                avatarUrl = identity?.avatarUrl,
                playCount = row.playCount,
                watchDurationSec = row.watchDurationSec,
                lastWatchedAtMs = row.lastWatchedAtMs,
            )
        }
    }

private suspend fun resolveAnonymousServerIds(
    resolvedServerId: String?,
    capabilitiesForServer: (suspend (String) -> MediaServerCapabilities)?,
    mediaServerRepository: MediaServerRepository?,
    userRepository: UserRepository,
): Set<String> {
    val capLookup = capabilitiesForServer ?: return emptySet()
    val candidateIds =
        when {
            resolvedServerId != null -> listOf(resolvedServerId)
            mediaServerRepository != null ->
                mediaServerRepository
                    .findAll()
                    .getOrNull()
                    ?.map { it.id }
                    .orEmpty()
            else ->
                userRepository
                    .findAll()
                    .getOrNull()
                    ?.mapTo(HashSet()) { it.serverId }
                    .orEmpty()
        }
    if (candidateIds.isEmpty()) return emptySet()
    val anonymous = HashSet<String>()
    for (sid in candidateIds) {
        if (!capLookup(sid).supportsUserIdentity) {
            anonymous += sid
        }
    }
    return anonymous
}

internal suspend fun findExcludedAnonymousRawUserIds(
    rawActiveUserIds: Set<String>,
    allLinks: Map<String, String>,
    userRepository: UserRepository,
    capabilitiesForServer: (suspend (String) -> MediaServerCapabilities)?,
): Set<String> {
    if (rawActiveUserIds.isEmpty()) return emptySet()
    val users = userRepository.findByIds(rawActiveUserIds).getOrNull() ?: return emptySet()
    val usersById = users.associateBy { it.id }
    val identitySupportedByServer = HashMap<String, Boolean>()
    val excluded = HashSet<String>()
    for (rawId in rawActiveUserIds) {
        if (rawId in allLinks) continue
        val user = usersById[rawId] ?: continue
        if (ViewerIdentity.isAnonymousStorageId(user.externalUserId)) {
            excluded += rawId
            continue
        }
        if (capabilitiesForServer != null) {
            val supportsIdentity =
                identitySupportedByServer.getOrPut(user.serverId) {
                    capabilitiesForServer(user.serverId).supportsUserIdentity
                }
            if (!supportsIdentity) excluded += rawId
        }
    }
    return excluded
}

private fun parseTopEntity(
    raw: String?,
    fieldErrors: MutableMap<String, String>,
): TopStatsEntity? {
    val normalized = raw?.trim()?.lowercase()
    return when (normalized) {
        "movies" -> TopStatsEntity.MOVIES
        "shows" -> TopStatsEntity.SHOWS
        "artists" -> TopStatsEntity.ARTISTS
        "channels" -> TopStatsEntity.CHANNELS
        "users" -> TopStatsEntity.USERS
        else -> {
            fieldErrors["entity"] = "Must be one of: movies, shows, artists, channels, users"
            null
        }
    }
}

private fun parseTopSortBy(
    raw: String?,
    fieldErrors: MutableMap<String, String>,
): TopStatsSortBy {
    val normalized = raw?.trim()?.takeIf { it.isNotEmpty() }?.lowercase() ?: return TopStatsSortBy.PLAYS
    return when (normalized) {
        "plays" -> TopStatsSortBy.PLAYS
        "duration" -> TopStatsSortBy.DURATION
        "uniqueviewers", "unique_viewers" -> TopStatsSortBy.UNIQUE_VIEWERS
        else -> {
            fieldErrors["sortBy"] = "Must be one of: plays, duration, uniqueViewers"
            TopStatsSortBy.PLAYS
        }
    }
}

private fun parseBoundedInt(
    raw: String?,
    field: String,
    min: Int,
    max: Int,
    defaultValue: Int,
    fieldErrors: MutableMap<String, String>,
): Int {
    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return defaultValue
    val parsed = trimmed.toIntOrNull()
    if (parsed == null || parsed !in min..max) {
        fieldErrors[field] = "Must be an integer between $min and $max"
        return defaultValue
    }
    return parsed
}

private fun parseIsoTimestampMs(
    raw: String?,
    field: String,
    fieldErrors: MutableMap<String, String>,
): Long? {
    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return try {
        OffsetDateTime.parse(trimmed).toInstant().toEpochMilli()
    } catch (_: DateTimeParseException) {
        fieldErrors[field] = "Must be a valid ISO-8601 timestamp"
        null
    }
}
