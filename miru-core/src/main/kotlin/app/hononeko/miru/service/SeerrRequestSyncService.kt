package app.hononeko.miru.service

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.integration.ExternalMediaRequest
import app.hononeko.miru.integration.ExternalMediaRequester
import app.hononeko.miru.integration.ExternalMediaType
import app.hononeko.miru.integration.IntegrationType
import app.hononeko.miru.integration.MediaRequestClientPort
import app.hononeko.miru.persistence.DatabaseTransactionRunner
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.SeerrRequestCacheRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.SeerrRequestRepository
import app.hononeko.miru.persistence.repository.UserRepository
import arrow.core.Either
import arrow.core.left
import arrow.core.raise.either
import kotlinx.coroutines.sync.Mutex
import java.util.Locale

private const val DEFAULT_MAX_PAGES = 200
private const val COMPACT_UUID_LENGTH = 32

/**
 * Summary of a single Seerr request synchronization run.
 */
data class SeerrSyncSummary(
    val syncedCount: Int = 0,
    val matchedMediaCount: Int = 0,
    val matchedUserCount: Int = 0,
    val prunedCount: Int = 0,
    val pagesFetched: Int = 0,
    val skippedReason: String? = null,
) {
    fun formatJobSummary(): String {
        if (skippedReason != null) return skippedReason
        val requestWord = if (syncedCount == 1) "request" else "requests"
        val base = "Synced $syncedCount Seerr $requestWord ($matchedMediaCount matched media, $matchedUserCount matched users)"
        return if (prunedCount > 0) "$base, pruned $prunedCount removed" else base
    }
}

/**
 * Pulls media requests from Seerr through [MediaRequestClientPort], resolves each request to
 * Miru's Canonical Media Graph (`media_entities`) and viewer/account identities, persists into
 * `seerr_requests_cache`, prunes deleted requests, and invalidates analytics caches (ADR-003).
 */
@Suppress("LongParameterList")
class SeerrRequestSyncService(
    private val externalIntegrationService: ExternalIntegrationService,
    private val mediaRequestClient: MediaRequestClientPort,
    private val seerrRequestRepository: SeerrRequestRepository,
    private val libraryRepository: LibraryRepository,
    private val userRepository: UserRepository,
    private val authAccountRepository: AuthAccountRepository,
    private val transactionRunner: DatabaseTransactionRunner = DatabaseTransactionRunner.Noop,
    private val onSyncCompleted: () -> Unit = {},
    private val pageSize: Int = MediaRequestClientPort.DEFAULT_PAGE_SIZE,
    private val maxPages: Int = DEFAULT_MAX_PAGES,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val syncMutex = Mutex()

    suspend fun runScheduledSync(): Either<MiruError, String> = syncAll().map(SeerrSyncSummary::formatJobSummary)

    suspend fun syncAll(): Either<MiruError, SeerrSyncSummary> {
        if (!syncMutex.tryLock()) {
            return MiruError.Conflict("Seerr request sync is already running").left()
        }
        return try {
            syncAllLocked()
        } finally {
            syncMutex.unlock()
        }
    }

    private suspend fun syncAllLocked(): Either<MiruError, SeerrSyncSummary> =
        either {
            val resolved = externalIntegrationService.resolve(IntegrationType.SEERR).bind()
            if (resolved == null) {
                return@either SeerrSyncSummary(skippedReason = "Seerr integration is not configured")
            }
            if (!resolved.enabled) {
                return@either SeerrSyncSummary(skippedReason = "Seerr integration is disabled")
            }
            val apiKey =
                resolved.secret?.takeIf { it.isNotBlank() }
                    ?: raise(
                        MiruError.ValidationError(
                            message = "Seerr API key is missing",
                            fieldErrors = mapOf("apiKey" to "is required"),
                        ),
                    )

            val (requests, pagesFetched) = fetchAllRequests(baseUrl = resolved.baseUrl, apiKey = apiKey).bind()
            val mediaEntityLookup = buildMediaEntityLookup(requests).bind()
            val userLookup = buildUserLookup().bind()
            val syncedAtMs = clock()

            val records =
                requests.map { req ->
                    val mediaEntityId = mediaEntityLookup.resolve(req)
                    val (miruUserId, miruAccountId) = userLookup.resolve(req.requester)
                    SeerrRequestCacheRecord(
                        requestId = req.requestId,
                        requestStatus = req.status,
                        mediaStatus = req.mediaStatus,
                        is4k = req.is4k,
                        mediaType = req.mediaType,
                        tmdbId = req.tmdbId,
                        tvdbId = req.tvdbId,
                        ratingKey = req.ratingKey,
                        ratingKey4k = req.ratingKey4k,
                        jellyfinMediaId = req.jellyfinMediaId,
                        jellyfinMediaId4k = req.jellyfinMediaId4k,
                        mediaEntityId = mediaEntityId,
                        seerrUserId = req.requester.externalUserId,
                        requesterPlexId = req.requester.plexId,
                        requesterJellyfinUserId = req.requester.jellyfinUserId,
                        requesterEmail = req.requester.email,
                        requesterDisplayName = req.requester.displayName,
                        miruUserId = miruUserId,
                        miruAccountId = miruAccountId,
                        requestedAtMs = req.requestedAtMs,
                        availableAtMs = req.availableAtMs,
                        syncedAtMs = syncedAtMs,
                    )
                }

            val activeIds = records.mapTo(HashSet(records.size)) { it.requestId }
            val prunedCount =
                transactionRunner
                    .withTransaction("seerr_sync_requests") {
                        if (records.isNotEmpty()) {
                            seerrRequestRepository.upsertBatch(records).bind()
                        }
                        seerrRequestRepository.pruneNotIn(activeIds).bind()
                    }.bind()

            onSyncCompleted()

            SeerrSyncSummary(
                syncedCount = records.size,
                matchedMediaCount = records.count { it.mediaEntityId != null },
                matchedUserCount = records.count { it.miruUserId != null || it.miruAccountId != null },
                prunedCount = prunedCount,
                pagesFetched = pagesFetched,
            )
        }

    private suspend fun fetchAllRequests(
        baseUrl: String,
        apiKey: String,
    ): Either<MiruError, Pair<List<ExternalMediaRequest>, Int>> =
        either {
            val byId = LinkedHashMap<Long, ExternalMediaRequest>()
            var skip = 0
            var pagesFetched = 0

            while (pagesFetched < maxPages) {
                val page =
                    mediaRequestClient
                        .fetchRequestsPage(
                            baseUrl = baseUrl,
                            apiKey = apiKey,
                            take = pageSize,
                            skip = skip,
                        ).bind()
                pagesFetched += 1
                if (page.results.isEmpty()) break

                for (item in page.results) {
                    byId[item.requestId] = item
                }
                skip += page.results.size
                val reachedLastPage = page.totalPages > 0 && page.page >= page.totalPages
                val reachedTotalResults = page.totalResults > 0 && skip >= page.totalResults
                val shortPage = page.results.size < pageSize && page.totalPages == 0 && page.totalResults == 0
                if (reachedLastPage || reachedTotalResults || shortPage) break
            }

            byId.values.toList() to pagesFetched
        }

    private suspend fun buildMediaEntityLookup(
        requests: List<ExternalMediaRequest>,
    ): Either<MiruError, MediaEntityLookup> =
        either {
            if (requests.isEmpty()) {
                return@either MediaEntityLookup(emptyMap(), emptyMap())
            }
            val guidsByType = HashMap<ExternalMediaType, Map<String, Long>>()
            val keysByType = HashMap<ExternalMediaType, Map<String, Long>>()

            for ((mediaType, group) in requests.groupBy { it.mediaType }) {
                val candidateGuids = LinkedHashSet<String>()
                for (req in group) {
                    req.tmdbId?.let { candidateGuids += "tmdb://$it" }
                    req.tvdbId?.let { candidateGuids += "tvdb://$it" }
                }
                val guidMatches =
                    if (candidateGuids.isEmpty()) {
                        emptyMap()
                    } else {
                        libraryRepository
                            .resolveMediaEntityIdsByExternalGuids(mediaType.miruMediaType, candidateGuids)
                            .bind()
                    }
                guidsByType[mediaType] = guidMatches

                val candidateKeys = LinkedHashSet<String>()
                for (req in group) {
                    val matchedByGuid =
                        req.tmdbId?.let { guidMatches["tmdb://$it"] }
                            ?: req.tvdbId?.let { guidMatches["tvdb://$it"] }
                    if (matchedByGuid == null) {
                        req.candidateMediaKeys().forEach { candidateKeys += it }
                    }
                }
                keysByType[mediaType] =
                    if (candidateKeys.isEmpty()) {
                        emptyMap()
                    } else {
                        libraryRepository
                            .resolveMediaEntityIdsByRatingKeys(mediaType.miruMediaType, candidateKeys)
                            .bind()
                    }
            }

            MediaEntityLookup(guidsByType = guidsByType, keysByType = keysByType)
        }

    private suspend fun buildUserLookup(): Either<MiruError, RequesterIdentityLookup> =
        either {
            val users = userRepository.findAll().bind()
            val mediaUserToAccount = authAccountRepository.findAllMediaUserLinks().bind()
            val accounts = authAccountRepository.findAll().bind()
            RequesterIdentityLookup.from(
                users = users,
                mediaUserToAccount = mediaUserToAccount,
                accounts = accounts,
            )
        }
}

private class MediaEntityLookup(
    private val guidsByType: Map<ExternalMediaType, Map<String, Long>>,
    private val keysByType: Map<ExternalMediaType, Map<String, Long>>,
) {
    fun resolve(request: ExternalMediaRequest): Long? {
        val guids = guidsByType[request.mediaType].orEmpty()
        val byGuid =
            request.tmdbId?.let { guids["tmdb://$it"] }
                ?: request.tvdbId?.let { guids["tvdb://$it"] }
        if (byGuid != null) return byGuid

        val keys = keysByType[request.mediaType].orEmpty()
        return request.candidateMediaKeys().firstNotNullOfOrNull { keys[it] }
    }
}

private fun ExternalMediaRequest.candidateMediaKeys(): List<String> {
    val raw =
        if (is4k) {
            listOf(ratingKey4k, jellyfinMediaId4k, ratingKey, jellyfinMediaId)
        } else {
            listOf(ratingKey, jellyfinMediaId, ratingKey4k, jellyfinMediaId4k)
        }
    return raw.mapNotNull { it?.trim()?.takeIf(String::isNotEmpty) }.distinct()
}

private class RequesterIdentityLookup(
    private val userByExternalId: Map<String, UserRecord>,
    private val userByNormalizedUuid: Map<String, UserRecord>,
    private val userByEmail: Map<String, UserRecord>,
    private val mediaUserToAccount: Map<String, String>,
    private val accountByEmail: Map<String, AuthAccountRecord>,
) {
    fun resolve(requester: ExternalMediaRequester): Pair<String?, String?> {
        val matchedUser =
            matchByPlexId(requester.plexId)
                ?: matchByJellyfinUserId(requester.jellyfinUserId)
                ?: matchByEmail(requester.email)
        val miruUserId = matchedUser?.id
        val miruAccountId =
            miruUserId?.let { mediaUserToAccount[it] }
                ?: requester.email
                    ?.trim()
                    ?.lowercase(Locale.ROOT)
                    ?.takeIf(String::isNotEmpty)
                    ?.let { accountByEmail[it]?.id }
        return miruUserId to miruAccountId
    }

    private fun matchByPlexId(plexId: String?): UserRecord? {
        val normalized = plexId?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty) ?: return null
        return userByExternalId[normalized]
    }

    private fun matchByJellyfinUserId(jellyfinUserId: String?): UserRecord? {
        val trimmed = jellyfinUserId?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty) ?: return null
        return userByExternalId[trimmed] ?: userByNormalizedUuid[trimmed.replace("-", "")]
    }

    private fun matchByEmail(email: String?): UserRecord? {
        val normalized = email?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty) ?: return null
        return userByEmail[normalized]
    }

    companion object {
        fun from(
            users: List<UserRecord>,
            mediaUserToAccount: Map<String, String>,
            accounts: List<AuthAccountRecord>,
        ): RequesterIdentityLookup {
            val orderedUsers = users.sortedWith(compareBy<UserRecord>({ it.isDeactivated }, { it.id }))
            val userByExternalId = HashMap<String, UserRecord>(orderedUsers.size)
            val userByNormalizedUuid = HashMap<String, UserRecord>(orderedUsers.size)
            val userByEmail = HashMap<String, UserRecord>(orderedUsers.size)

            for (user in orderedUsers) {
                val extKey = user.externalUserId.trim().lowercase(Locale.ROOT)
                if (extKey.isNotEmpty()) {
                    userByExternalId.putIfAbsent(extKey, user)
                    val compactUuid = extKey.replace("-", "")
                    if (compactUuid.length == COMPACT_UUID_LENGTH) {
                        userByNormalizedUuid.putIfAbsent(compactUuid, user)
                    }
                }
                val emailKey = user.email?.trim()?.lowercase(Locale.ROOT)
                if (!emailKey.isNullOrEmpty()) {
                    userByEmail.putIfAbsent(emailKey, user)
                }
            }

            val orderedAccounts =
                accounts.sortedWith(
                    compareBy<AuthAccountRecord>(
                        { it.disabled },
                        { it.authProvider == "UNCLAIMED" },
                        { it.id },
                    ),
                )
            val accountByEmail = HashMap<String, AuthAccountRecord>(orderedAccounts.size)
            for (account in orderedAccounts) {
                val emailKey = account.email?.trim()?.lowercase(Locale.ROOT)
                if (!emailKey.isNullOrEmpty()) {
                    accountByEmail.putIfAbsent(emailKey, account)
                }
            }

            return RequesterIdentityLookup(
                userByExternalId = userByExternalId,
                userByNormalizedUuid = userByNormalizedUuid,
                userByEmail = userByEmail,
                mediaUserToAccount = mediaUserToAccount,
                accountByEmail = accountByEmail,
            )
        }
    }
}
