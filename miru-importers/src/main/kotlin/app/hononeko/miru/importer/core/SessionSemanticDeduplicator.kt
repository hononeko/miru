package app.hononeko.miru.importer.core

import app.hononeko.miru.domain.MediaProviderGuid
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.foldTitleForGraph
import app.hononeko.miru.domain.normalizeShowTitle
import app.hononeko.miru.persistence.model.CanonicalMediaEntityLookupInput
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.repository.ImportHistoryQueryRepository
import arrow.core.Either
import arrow.core.raise.either
import java.util.Locale

private const val DRY_RUN_USER_PREFIX = "dry-run-user-"

/**
 * Session-scoped [BatchSemanticDeduplicator] backed by [SemanticDedupIndex] and read-only
 * [ImportHistoryQueryRepository] queries.
 *
 * Lazily preloads existing play windows for every canonical viewer scope (`auth_account_id`
 * across all linked media servers, or individual `media_user_id` when unlinked) and resolves
 * canonical `media_entity_id` references in batches without writing to the database.
 */
internal class SessionSemanticDeduplicator(
    private val historyReadRepository: ImportHistoryQueryRepository,
    private val mediaUserToAccount: Map<String, String>,
    private val pendingExternalGuids: Map<String, List<String>>,
    toleranceMs: Long,
    sinceMs: Long?,
    private val pendingGrandparentExternalGuids: Map<String, List<String>> = emptyMap(),
    private val deduplicateWithinImport: Boolean = true,
) : BatchSemanticDeduplicator {
    private val effectiveToleranceMs = toleranceMs.coerceAtLeast(0L)
    private val minStoppedAtMs: Long? = sinceMs?.let { (it - effectiveToleranceMs).coerceAtLeast(0L) }
    private val accountToMediaUsers: Map<String, Set<String>> =
        buildMap<String, MutableSet<String>> {
            for ((mediaUserId, accountId) in mediaUserToAccount) {
                getOrPut(accountId) { LinkedHashSet() } += mediaUserId
            }
        }
    private val index = SemanticDedupIndex(toleranceMs = effectiveToleranceMs)
    private val loadedHistoryUserIds = HashSet<String>()
    private val syntheticEntityIdByKey = HashMap<String, Long>()
    private var nextSyntheticEntityId = -1L

    override suspend fun findSemanticDuplicateIds(
        records: List<PlaybackHistoryRecord>,
    ): Either<MiruError, Set<String>> =
        either {
            if (records.isEmpty()) return@either emptySet()
            ensureViewerScopesLoaded(records).bind()
            // Zero-cost fast path: when intra-import deduplication is disabled and no existing plays
            // exist across any loaded viewer scope, no record can match or populate the index.
            if (!deduplicateWithinImport && index.entryCount == 0) {
                return@either emptySet()
            }

            val lookupInputs =
                records.map { record ->
                    CanonicalMediaEntityLookupInput(
                        serverId = record.serverId,
                        ratingKey = record.media.ratingKey,
                        mediaType = record.media.mediaType,
                        title = record.media.title,
                        grandparentTitle = record.media.grandparentTitle,
                        year = record.media.year,
                        providerGuid = record.media.providerGuid,
                        externalGuids = pendingExternalGuids[record.id].orEmpty(),
                        grandparentProviderGuid = record.media.grandparentProviderGuid,
                        grandparentExternalGuids = pendingGrandparentExternalGuids[record.id].orEmpty(),
                    )
                }
            val resolvedEntityIds = historyReadRepository.resolveExistingMediaEntityIds(lookupInputs).bind()

            val duplicateIds = HashSet<String>()
            for ((idx, record) in records.withIndex()) {
                if (isSemanticDuplicateAndRecord(record, lookupInputs[idx], resolvedEntityIds[idx])) {
                    duplicateIds += record.id
                }
            }
            duplicateIds
        }

    private suspend fun ensureViewerScopesLoaded(
        records: List<PlaybackHistoryRecord>,
    ): Either<MiruError, Unit> =
        either {
            val usersToLoad = LinkedHashSet<String>()
            for (record in records) {
                val userId = record.userId
                val accountId = mediaUserToAccount[userId]
                val scopeUsers =
                    if (accountId != null) {
                        accountToMediaUsers[accountId].orEmpty() + userId
                    } else {
                        setOf(userId)
                    }
                for (scopeUserId in scopeUsers) {
                    if (!scopeUserId.startsWith(DRY_RUN_USER_PREFIX) && scopeUserId !in loadedHistoryUserIds) {
                        usersToLoad += scopeUserId
                    }
                }
            }
            if (usersToLoad.isEmpty()) return@either

            val existingPlays =
                historyReadRepository
                    .listSemanticDedupPlays(
                        userIds = usersToLoad,
                        minStoppedAtMs = minStoppedAtMs,
                    ).bind()
            loadedHistoryUserIds.addAll(usersToLoad)

            for (play in existingPlays) {
                val viewerKey = canonicalViewerKey(play.userId)
                val mediaKeys =
                    SemanticDeduplicator.buildMediaKeys(
                        mediaEntityId = play.mediaEntityId,
                        mediaType = play.mediaType,
                        parentIndex = play.parentIndex,
                        mediaIndex = play.mediaIndex,
                        title = play.title,
                    )
                index.add(
                    viewerKey = viewerKey,
                    mediaKeys = mediaKeys,
                    window = SemanticPlayWindow(startedAtMs = play.startedAtMs, stoppedAtMs = play.stoppedAtMs),
                )
            }
        }

    private fun isSemanticDuplicateAndRecord(
        record: PlaybackHistoryRecord,
        lookupInput: CanonicalMediaEntityLookupInput,
        resolvedDbEntityId: Long?,
    ): Boolean {
        val viewerKey = canonicalViewerKey(record.userId)
        val window = SemanticPlayWindow(startedAtMs = record.startedAtMs, stoppedAtMs = record.stoppedAtMs)
        val sessionKey = buildSessionFallbackKey(lookupInput)

        if (resolvedDbEntityId != null) {
            val dbKeys = buildMediaKeys(resolvedDbEntityId, record)
            val aliasSyntheticId = if (deduplicateWithinImport) sessionKey?.let { syntheticEntityIdByKey[it] } else null
            val aliasKeys = aliasSyntheticId?.let { buildMediaKeys(it, record) }
            if (deduplicateWithinImport && aliasKeys == null) {
                return index.checkAndRecord(viewerKey, dbKeys, window)
            }
            val isDup =
                index.hasMatch(viewerKey, dbKeys, window) ||
                    (aliasKeys != null && index.hasMatch(viewerKey, aliasKeys, window))
            if (!isDup && deduplicateWithinImport) {
                index.add(viewerKey, dbKeys, window)
                if (aliasKeys != null) {
                    index.add(viewerKey, aliasKeys, window)
                }
            }
            return isDup
        }

        if (!deduplicateWithinImport || sessionKey == null) return false
        val syntheticId = syntheticEntityIdByKey.getOrPut(sessionKey) { nextSyntheticEntityId-- }
        val syntheticKeys = buildMediaKeys(syntheticId, record)
        return index.checkAndRecord(viewerKey, syntheticKeys, window)
    }

    private fun buildMediaKeys(
        entityId: Long,
        record: PlaybackHistoryRecord,
    ): SemanticPlayMediaKeys =
        SemanticDeduplicator.buildMediaKeys(
            mediaEntityId = entityId,
            mediaType = record.media.mediaType,
            parentIndex = record.media.parentIndex,
            mediaIndex = record.media.mediaIndex,
            title = record.media.title,
        )

    private fun canonicalViewerKey(userId: String): String =
        mediaUserToAccount[userId]?.let { "account:$it" } ?: "user:$userId"

    private fun buildSessionFallbackKey(input: CanonicalMediaEntityLookupInput): String? {
        val type = input.mediaType.trim().lowercase(Locale.ROOT)
        return when (type) {
            "episode" -> {
                val showGuid =
                    MediaProviderGuid.selectPrimary(
                        MediaProviderGuid.normalizeAll(
                            buildList(input.grandparentExternalGuids.size + 1) {
                                input.grandparentProviderGuid?.let(::add)
                                addAll(input.grandparentExternalGuids)
                            },
                        ),
                    )
                if (showGuid != null) {
                    "guid:show:$showGuid"
                } else {
                    val showTitle = foldTitleForGraph(normalizeShowTitle(input.grandparentTitle, input.title))
                    showTitle.takeIf { it.isNotEmpty() }?.let { "fb:show:$it" }
                }
            }
            "movie" -> {
                val primaryGuid =
                    MediaProviderGuid.selectPrimary(
                        MediaProviderGuid.normalizeAll(
                            buildList {
                                input.providerGuid?.let(::add)
                                addAll(input.externalGuids)
                            },
                        ),
                    )
                if (primaryGuid != null) {
                    "guid:movie:$primaryGuid"
                } else {
                    val title = foldTitleForGraph(input.title)
                    title.takeIf { it.isNotEmpty() }?.let { "fb:movie:$it:${input.year ?: 0}" }
                }
            }
            "track" -> {
                val primaryGuid =
                    MediaProviderGuid.selectPrimary(
                        MediaProviderGuid.normalizeAll(
                            buildList {
                                input.providerGuid?.let(::add)
                                addAll(input.externalGuids)
                            },
                        ),
                    )
                if (primaryGuid != null) {
                    "guid:track:$primaryGuid"
                } else {
                    val title = foldTitleForGraph(input.title)
                    val artist = input.grandparentTitle?.let(::foldTitleForGraph).orEmpty()
                    title.takeIf { it.isNotEmpty() }?.let { "fb:track:$artist:$it" }
                }
            }
            else -> {
                val primaryGuid =
                    MediaProviderGuid.selectPrimary(
                        MediaProviderGuid.normalizeAll(
                            buildList {
                                input.providerGuid?.let(::add)
                                addAll(input.externalGuids)
                            },
                        ),
                    )
                if (primaryGuid != null) {
                    "guid:$type:$primaryGuid"
                } else {
                    val title = foldTitleForGraph(input.title)
                    val parent = input.grandparentTitle?.let(::foldTitleForGraph).orEmpty()
                    title.takeIf { it.isNotEmpty() }?.let { "fb:$type:$parent:$it:${input.year ?: 0}" }
                }
            }
        }
    }
}
