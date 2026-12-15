package app.hononeko.miru.service

import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.normalizedDisplayName
import app.hononeko.miru.integration.ExternalMediaType
import app.hononeko.miru.integration.IntegrationType
import app.hononeko.miru.integration.SeerrConfigJson
import app.hononeko.miru.integration.SeerrDeepLinkUrl
import app.hononeko.miru.persistence.model.AuthAccountProfileRecord
import app.hononeko.miru.persistence.model.ZombieRequestFilter
import app.hononeko.miru.persistence.model.ZombieRequestReportRecord
import app.hononeko.miru.persistence.model.ZombieRequestScope
import app.hononeko.miru.persistence.model.ZombieRequestSort
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.ExternalIntegrationRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.SeerrRequestRepository
import app.hononeko.miru.persistence.repository.UserRepository
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure

data class ZombieRequesterBreakdownItem(
    val requesterKey: String,
    val displayName: String,
    val miruUserId: String?,
    val miruAccountId: String?,
    val requesterMatched: Boolean,
    val zombieCount: Int,
    val totalReclaimableBytes: Long,
)

data class ZombieRequestItem(
    val requestId: Long,
    val mediaType: ExternalMediaType,
    val is4k: Boolean,
    val tmdbId: Long? = null,
    val seerrUrl: String? = null,
    val title: String,
    val year: Int?,
    val ratingKey: String,
    val serverId: String,
    val serverName: String?,
    val serverType: String?,
    val thumbPath: String?,
    val fileSizeBytes: Long?,
    val videoResolution: String?,
    val episodeCount: Int?,
    val requesterKey: String,
    val requesterDisplayName: String,
    val miruUserId: String?,
    val miruAccountId: String?,
    val requesterMatched: Boolean,
    val requestedAtMs: Long,
    val availableAtMs: Long,
    val daysSinceAvailable: Int,
    val totalPlayCount: Long,
    val requesterPlayCount: Long,
)

data class ZombieRequestsResult(
    val seerrConfigured: Boolean,
    val seerrEnabled: Boolean,
    val cachedRequestCount: Long,
    val unwatchedDays: Int,
    val scope: ZombieRequestScope,
    val sort: ZombieRequestSort,
    val totalZombieCount: Int,
    val totalReclaimableBytes: Long,
    val requesterBreakdown: List<ZombieRequesterBreakdownItem>,
    val items: List<ZombieRequestItem>,
)

/**
 * Admin-only service surfacing Seerr-requested items that have sat unwatched past a configurable
 * threshold, enriched with canonical Miru viewer identities and media-server metadata (MRU-165).
 */
@Suppress("LongParameterList")
class ZombieRequestService(
    private val externalIntegrationRepository: ExternalIntegrationRepository,
    private val seerrRequestRepository: SeerrRequestRepository,
    private val mediaServerRepository: MediaServerRepository,
    private val userRepository: UserRepository,
    private val authAccountRepository: AuthAccountRepository,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    @Suppress("LongParameterList")
    suspend fun getZombieRequests(
        principal: MiruPrincipal,
        serverId: String? = null,
        unwatchedDays: Int = DEFAULT_UNWATCHED_DAYS,
        scopeRaw: String? = null,
        requesterId: String? = null,
        mediaTypeRaw: String? = null,
        sortRaw: String? = null,
        limit: Int = DEFAULT_LIMIT,
        offset: Int = 0,
    ): Either<MiruError, ZombieRequestsResult> =
        either {
            principal.requireAdmin().bind()
            val params =
                validateParams(
                    unwatchedDays = unwatchedDays,
                    scopeRaw = scopeRaw,
                    mediaTypeRaw = mediaTypeRaw,
                    sortRaw = sortRaw,
                    limit = limit,
                    offset = offset,
                ).bind()
            val normalizedServerId = mediaServerRepository.resolveOptionalServerId(serverId).bind()
            val normalizedRequesterId = requesterId?.trim()?.takeIf(String::isNotEmpty)

            val integration = externalIntegrationRepository.findByType(IntegrationType.SEERR).bind()
            if (integration == null) {
                return@either ZombieRequestsResult(
                    seerrConfigured = false,
                    seerrEnabled = false,
                    cachedRequestCount = 0L,
                    unwatchedDays = params.unwatchedDays,
                    scope = params.scope,
                    sort = params.sort,
                    totalZombieCount = 0,
                    totalReclaimableBytes = 0L,
                    requesterBreakdown = emptyList(),
                    items = emptyList(),
                )
            }

            val cachedCount = seerrRequestRepository.count().bind()
            val nowMs = clock()
            val cutoffMs = nowMs - params.unwatchedDays.toLong() * MILLIS_PER_DAY
            val report =
                seerrRequestRepository
                    .findZombieRequests(
                        ZombieRequestFilter(
                            unwatchedCutoffMs = cutoffMs,
                            scope = params.scope,
                            serverId = normalizedServerId,
                            requesterId = normalizedRequesterId,
                            mediaType = params.mediaType,
                            sort = params.sort,
                            limit = params.limit,
                            offset = params.offset,
                        ),
                    ).bind()

            val serversById = mediaServerRepository.findAll().bind().associateBy { it.id }
            val identityBundle = loadRequesterIdentities(report).bind()
            val seerrExternalUrl = SeerrConfigJson.parse(integration.configJson).externalUrl

            ZombieRequestsResult(
                seerrConfigured = true,
                seerrEnabled = integration.enabled,
                cachedRequestCount = cachedCount,
                unwatchedDays = params.unwatchedDays,
                scope = params.scope,
                sort = params.sort,
                totalZombieCount = report.totalZombieCount,
                totalReclaimableBytes = report.totalReclaimableBytes,
                requesterBreakdown =
                    report.requesterBreakdown.map { row ->
                        ZombieRequesterBreakdownItem(
                            requesterKey = row.requesterKey,
                            displayName =
                                resolveRequesterDisplayName(
                                    miruAccountId = row.miruAccountId,
                                    miruUserId = row.miruUserId,
                                    seerrDisplayName = row.requesterDisplayName,
                                    identities = identityBundle,
                                ),
                            miruUserId = row.miruUserId,
                            miruAccountId = row.miruAccountId,
                            requesterMatched = row.requesterMatched,
                            zombieCount = row.zombieCount,
                            totalReclaimableBytes = row.totalReclaimableBytes,
                        )
                    },
                items =
                    report.items.map { item ->
                        val server = serversById[item.serverId]
                        val daysSinceAvailable = ((nowMs - item.availableAtMs) / MILLIS_PER_DAY).coerceAtLeast(0L).toInt()
                        ZombieRequestItem(
                            requestId = item.requestId,
                            mediaType = item.mediaType,
                            is4k = item.is4k,
                            tmdbId = item.tmdbId,
                            seerrUrl = SeerrDeepLinkUrl.buildTitleUrl(seerrExternalUrl, item.mediaType, item.tmdbId),
                            title = item.title,
                            year = item.year,
                            ratingKey = item.ratingKey,
                            serverId = item.serverId,
                            serverName = server?.name?.normalizedDisplayName(),
                            serverType = server?.serverType?.lowercase(),
                            thumbPath = item.thumbPath,
                            fileSizeBytes = item.fileSizeBytes,
                            videoResolution = item.videoResolution,
                            episodeCount = item.episodeCount,
                            requesterKey = item.requesterKey,
                            requesterDisplayName =
                                resolveRequesterDisplayName(
                                    miruAccountId = item.miruAccountId,
                                    miruUserId = item.miruUserId,
                                    seerrDisplayName = item.requesterDisplayName,
                                    identities = identityBundle,
                                ),
                            miruUserId = item.miruUserId,
                            miruAccountId = item.miruAccountId,
                            requesterMatched = item.requesterMatched,
                            requestedAtMs = item.requestedAtMs,
                            availableAtMs = item.availableAtMs,
                            daysSinceAvailable = daysSinceAvailable,
                            totalPlayCount = item.totalPlayCount,
                            requesterPlayCount = item.requesterPlayCount,
                        )
                    },
            )
        }

    private suspend fun loadRequesterIdentities(report: ZombieRequestReportRecord): Either<MiruError, RequesterIdentityBundle> =
        either {
            val mediaUserIds = LinkedHashSet<String>()
            val accountIds = LinkedHashSet<String>()
            for (item in report.items) {
                item.miruUserId?.let { mediaUserIds += it }
                item.miruAccountId?.let { accountIds += it }
            }
            for (row in report.requesterBreakdown) {
                row.miruUserId?.let { mediaUserIds += it }
                row.miruAccountId?.let { accountIds += it }
            }
            val mediaIdentities =
                if (mediaUserIds.isEmpty()) {
                    emptyMap()
                } else {
                    ViewerIdentityResolver
                        .resolveMediaUserIdentities(
                            userRepository = userRepository,
                            authAccountRepository = authAccountRepository,
                            mediaUserIds = mediaUserIds,
                        ).bind()
                }
            val accountProfiles =
                if (accountIds.isEmpty()) {
                    emptyMap()
                } else {
                    authAccountRepository.findProfilesByIds(accountIds).bind()
                }
            RequesterIdentityBundle(
                mediaIdentities = mediaIdentities,
                accountProfiles = accountProfiles,
            )
        }

    private fun resolveRequesterDisplayName(
        miruAccountId: String?,
        miruUserId: String?,
        seerrDisplayName: String?,
        identities: RequesterIdentityBundle,
    ): String {
        val accountProfile = miruAccountId?.let { identities.accountProfiles[it] }
        val mediaIdentity = miruUserId?.let { identities.mediaIdentities[it] }
        return accountProfile?.displayName.normalizedDisplayName()
            ?: mediaIdentity?.displayName.normalizedDisplayName()
            ?: accountProfile?.username.normalizedDisplayName()
            ?: mediaIdentity?.user?.username.normalizedDisplayName()
            ?: seerrDisplayName.normalizedDisplayName()
            ?: UNKNOWN_REQUESTER_LABEL
    }

    @Suppress("LongParameterList")
    private fun validateParams(
        unwatchedDays: Int,
        scopeRaw: String?,
        mediaTypeRaw: String?,
        sortRaw: String?,
        limit: Int,
        offset: Int,
    ): Either<MiruError.ValidationError, ValidatedZombieParams> =
        either {
            ensure(unwatchedDays in MIN_UNWATCHED_DAYS..MAX_UNWATCHED_DAYS) {
                MiruError.ValidationError(
                    message = "Invalid unwatchedDays parameter",
                    fieldErrors = mapOf("unwatchedDays" to "must be between $MIN_UNWATCHED_DAYS and $MAX_UNWATCHED_DAYS"),
                )
            }
            ensure(limit in 1..MAX_LIMIT) {
                MiruError.ValidationError(
                    message = "Invalid limit parameter",
                    fieldErrors = mapOf("limit" to "must be between 1 and $MAX_LIMIT"),
                )
            }
            ensure(offset >= 0) {
                MiruError.ValidationError(
                    message = "Invalid offset parameter",
                    fieldErrors = mapOf("offset" to "must be 0 or greater"),
                )
            }
            val scope =
                if (scopeRaw.isNullOrBlank()) {
                    ZombieRequestScope.ANYONE
                } else {
                    ZombieRequestScope.parse(scopeRaw)
                        ?: raise(
                            MiruError.ValidationError(
                                message = "Invalid scope parameter",
                                fieldErrors = mapOf("scope" to "must be 'anyone' or 'requester'"),
                            ),
                        )
                }
            val mediaType =
                if (mediaTypeRaw.isNullOrBlank()) {
                    null
                } else {
                    ExternalMediaType.parse(mediaTypeRaw)
                        ?: raise(
                            MiruError.ValidationError(
                                message = "Invalid mediaType parameter",
                                fieldErrors = mapOf("mediaType" to "must be 'movie' or 'tv'"),
                            ),
                        )
                }
            val sort =
                if (sortRaw.isNullOrBlank()) {
                    ZombieRequestSort.SIZE_DESC
                } else {
                    ZombieRequestSort.parse(sortRaw)
                        ?: raise(
                            MiruError.ValidationError(
                                message = "Invalid sort parameter",
                                fieldErrors = mapOf("sort" to "must be one of size_desc, size_asc, age_desc, age_asc"),
                            ),
                        )
                }
            ValidatedZombieParams(
                unwatchedDays = unwatchedDays,
                scope = scope,
                mediaType = mediaType,
                sort = sort,
                limit = limit,
                offset = offset,
            )
        }

    private data class ValidatedZombieParams(
        val unwatchedDays: Int,
        val scope: ZombieRequestScope,
        val mediaType: ExternalMediaType?,
        val sort: ZombieRequestSort,
        val limit: Int,
        val offset: Int,
    )

    private data class RequesterIdentityBundle(
        val mediaIdentities: Map<String, ResolvedMediaUserIdentity>,
        val accountProfiles: Map<String, AuthAccountProfileRecord>,
    )

    companion object {
        const val DEFAULT_UNWATCHED_DAYS = 60
        const val MIN_UNWATCHED_DAYS = 1
        const val MAX_UNWATCHED_DAYS = 3_650
        const val DEFAULT_LIMIT = 50
        const val MAX_LIMIT = 500
        private const val MILLIS_PER_DAY = 86_400_000L
        private const val UNKNOWN_REQUESTER_LABEL = "Unknown requester"
    }
}
