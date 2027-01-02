package app.hononeko.miru.service

import app.hononeko.miru.canonical.CanonicalActorRef
import app.hononeko.miru.canonical.CanonicalRequestMediaType
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.normalizeTmdbPosterPath
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.MediaRequestCacheRecord
import app.hononeko.miru.persistence.model.MediaRequestDetailPayload
import app.hononeko.miru.persistence.model.MediaRequestEntityMetadata
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.requests.CanonicalMediaRequest
import app.hononeko.miru.requests.CanonicalMediaTitleInfo
import app.hononeko.miru.requests.CanonicalRequestProvider
import java.util.Locale

private const val MAX_REDACT_ERROR_LEN = 240
private const val MEDIA_REQUEST_COMPACT_UUID_LENGTH = 32

internal fun toCacheRecord(
    provider: CanonicalRequestProvider,
    req: CanonicalMediaRequest,
    mediaEntityId: Long?,
    entityMetadata: Map<Long, MediaRequestEntityMetadata>,
    actorLookup: CanonicalActorIdentityLookup,
    syncedAtMs: Long,
    idGenerator: () -> String,
    existingRecord: MediaRequestCacheRecord? = null,
    fallbackTitleInfo: CanonicalMediaTitleInfo? = null,
): MediaRequestCacheRecord {
    val source = provider.source
    val meta = mediaEntityId?.let { entityMetadata[it] }
    val (resolvedUserId, resolvedAccountId) = actorLookup.resolve(req.requester, source.serverId)
    val primaryMirror = req.mirrorRefs.firstOrNull()
    val resolvedExternalRequesterId =
        req.requester?.externalUserId
            ?: req.requester?.externalProfileId
            ?: req.requester?.plexId
            ?: req.requester?.jellyfinUserId
            ?: existingRecord?.externalRequesterId
    return MediaRequestCacheRecord(
        id = existingRecord?.id ?: idGenerator(),
        sourceType = source.providerType.trim().lowercase(Locale.ROOT),
        sourceInstanceId = source.instanceId,
        serverId = source.serverId,
        externalRequestId = req.externalId,
        requestStatus = req.status,
        mediaStatus = req.mediaStatus,
        is4k = req.is4k,
        mediaType = req.mediaType,
        title =
            req.title
                ?: meta?.title
                ?: existingRecord?.title
                ?: fallbackTitleInfo?.title?.trim()?.takeIf(String::isNotEmpty),
        year = req.year ?: meta?.year ?: existingRecord?.year ?: fallbackTitleInfo?.year,
        seasons = req.seasons,
        tmdbId = req.externalIds.tmdbId ?: existingRecord?.tmdbId,
        tvdbId = req.externalIds.tvdbId ?: existingRecord?.tvdbId,
        ratingKey = req.externalIds.ratingKey ?: req.externalIds.contentId ?: existingRecord?.ratingKey,
        ratingKey4k = req.externalIds.ratingKey4k ?: existingRecord?.ratingKey4k,
        jellyfinMediaId = req.externalIds.jellyfinMediaId ?: existingRecord?.jellyfinMediaId,
        jellyfinMediaId4k = req.externalIds.jellyfinMediaId4k ?: existingRecord?.jellyfinMediaId4k,
        mediaEntityId = mediaEntityId ?: existingRecord?.mediaEntityId,
        externalRequesterId = resolvedExternalRequesterId,
        miruUserId = resolvedUserId ?: existingRecord?.miruUserId,
        miruAccountId = resolvedAccountId ?: existingRecord?.miruAccountId,
        requesterDisplayName = req.requester?.displayName ?: existingRecord?.requesterDisplayName,
        sourceOrigin = req.sourceOrigin,
        mirroredProviderHint =
            primaryMirror
                ?.providerHint
                ?.trim()
                ?.lowercase(Locale.ROOT)
                ?.takeIf(String::isNotEmpty),
        mirroredExternalId = primaryMirror?.externalId?.trim()?.takeIf(String::isNotEmpty),
        detail =
            MediaRequestDetailPayload(
                outcomeReason = req.outcomeReason,
                targets = req.targets,
                download = req.download,
                seasonProgress = req.seasonProgress,
                mirrorRefs = req.mirrorRefs,
                posterPath =
                    normalizeTmdbPosterPath(fallbackTitleInfo?.posterPath)
                        ?: normalizeTmdbPosterPath(existingRecord?.detail?.posterPath),
            ),
        requestedAtMs = req.requestedAtMs,
        approvedAtMs = req.approvedAtMs,
        availableAtMs = req.availableAtMs,
        updatedAtMs = req.updatedAtMs,
        syncedAtMs = syncedAtMs,
    )
}

internal fun redactRequestSyncError(error: MiruError): String =
    when (error) {
        is MiruError.UpstreamAuthError ->
            (error.detail ?: error.message).trim().take(MAX_REDACT_ERROR_LEN)
        is MiruError.UpstreamUnavailable ->
            "Upstream provider '${error.provider}' is currently unavailable"
        is MiruError.Conflict -> error.message.trim().take(MAX_REDACT_ERROR_LEN)
        is MiruError.ValidationError -> error.message.trim().take(MAX_REDACT_ERROR_LEN)
        else -> "Sync failed due to an internal error"
    }

internal class CanonicalMediaEntityLookup(
    private val guidsByType: Map<CanonicalRequestMediaType, Map<String, Long>>,
    private val keysByType: Map<CanonicalRequestMediaType, Map<String, Long>>,
) {
    fun resolve(request: CanonicalMediaRequest): Long? {
        val guids = guidsByType[request.mediaType].orEmpty()
        val byGuid =
            request.externalIds.tmdbId?.let { guids["tmdb://$it"] }
                ?: request.externalIds.tvdbId?.let { guids["tvdb://$it"] }
                ?: request.externalIds.imdbId?.trim()?.let { guids["imdb://$it"] }
        if (byGuid != null) return byGuid

        val keys = keysByType[request.mediaType].orEmpty()
        return request.candidateMediaKeys().firstNotNullOfOrNull { keys[it] }
    }
}

internal fun CanonicalMediaRequest.candidateMediaKeys(): List<String> {
    val ext = externalIds
    val raw =
        if (is4k) {
            listOf(ext.ratingKey4k, ext.jellyfinMediaId4k, ext.ratingKey, ext.jellyfinMediaId, ext.contentId, ext.seriesId)
        } else {
            listOf(ext.ratingKey, ext.jellyfinMediaId, ext.contentId, ext.seriesId, ext.ratingKey4k, ext.jellyfinMediaId4k)
        }
    return raw.mapNotNull { it?.trim()?.takeIf(String::isNotEmpty) }.distinct()
}

internal class CanonicalActorIdentityLookup(
    private val userByServerAndExternalId: Map<Pair<String, String>, UserRecord>,
    private val userByExternalId: Map<String, UserRecord>,
    private val userByNormalizedUuid: Map<String, UserRecord>,
    private val userByEmail: Map<String, UserRecord>,
    private val mediaUserToAccount: Map<String, String>,
    private val accountByEmail: Map<String, AuthAccountRecord>,
) {
    fun resolve(
        actor: CanonicalActorRef?,
        serverId: String?,
    ): Pair<String?, String?> {
        if (actor == null || actor.isEmpty) return null to null
        val matchedUser =
            matchByServerExternalId(serverId, actor.externalUserId)
                ?: matchByServerExternalId(serverId, actor.externalProfileId)
                ?: matchByExternalId(actor.plexId)
                ?: matchByUuidOrExternalId(actor.jellyfinUserId)
                ?: matchByEmail(actor.email)
        val miruUserId = matchedUser?.id
        val miruAccountId =
            miruUserId?.let { mediaUserToAccount[it] }
                ?: actor.email
                    ?.trim()
                    ?.lowercase(Locale.ROOT)
                    ?.takeIf(String::isNotEmpty)
                    ?.let { accountByEmail[it]?.id }
        return miruUserId to miruAccountId
    }

    private fun matchByServerExternalId(
        serverId: String?,
        externalId: String?,
    ): UserRecord? {
        val sid = serverId?.trim()?.takeIf(String::isNotEmpty) ?: return null
        val normalized = externalId?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty) ?: return null
        return userByServerAndExternalId[sid to normalized]
    }

    private fun matchByExternalId(externalId: String?): UserRecord? {
        val normalized = externalId?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty) ?: return null
        return userByExternalId[normalized]
    }

    private fun matchByUuidOrExternalId(raw: String?): UserRecord? {
        val trimmed = raw?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty) ?: return null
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
        ): CanonicalActorIdentityLookup {
            val orderedUsers = users.sortedWith(compareBy<UserRecord>({ it.isDeactivated }, { it.id }))
            val userByServerAndExternalId = HashMap<Pair<String, String>, UserRecord>(orderedUsers.size)
            val userByExternalId = HashMap<String, UserRecord>(orderedUsers.size)
            val userByNormalizedUuid = HashMap<String, UserRecord>(orderedUsers.size)
            val userByEmail = HashMap<String, UserRecord>(orderedUsers.size)

            for (user in orderedUsers) {
                val extKey = user.externalUserId.trim().lowercase(Locale.ROOT)
                if (extKey.isNotEmpty()) {
                    userByServerAndExternalId.putIfAbsent(user.serverId to extKey, user)
                    userByExternalId.putIfAbsent(extKey, user)
                    val compactUuid = extKey.replace("-", "")
                    if (compactUuid.length == MEDIA_REQUEST_COMPACT_UUID_LENGTH) {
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

            return CanonicalActorIdentityLookup(
                userByServerAndExternalId = userByServerAndExternalId,
                userByExternalId = userByExternalId,
                userByNormalizedUuid = userByNormalizedUuid,
                userByEmail = userByEmail,
                mediaUserToAccount = mediaUserToAccount,
                accountByEmail = accountByEmail,
            )
        }
    }
}
