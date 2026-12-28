package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.ResolvedLibraryAccess
import app.hononeko.miru.persistence.model.UserLibraryAccessRecord
import arrow.core.Either

/** Read-only CQRS access-control port for per-user library share records and section-key resolution. */
interface LibraryAccessReadRepository {
    suspend fun findUserLibraryAccessByServer(
        serverId: String,
    ): Either<MiruError.PersistenceError, List<UserLibraryAccessRecord>>

    suspend fun findAccessibleLibrariesForMediaUsers(
        mediaUserIds: Set<String>,
    ): Either<MiruError.PersistenceError, ResolvedLibraryAccess>

    suspend fun findSectionKeysByRatingKey(
        ratingKey: String,
    ): Either<MiruError.PersistenceError, Set<Pair<String, String>>>

    /**
     * Fast single-server lookup resolving a cached `section_key` for `(serverId, ratingKey)` from
     * `media_items_cache` (matching `rating_key` or `grandparent_rating_key`). Returns `null` when uncached.
     */
    suspend fun findSectionKeyForRatingKey(
        serverId: String,
        ratingKey: String,
    ): Either<MiruError.PersistenceError, String?>
}

/** Write-only CQRS access-control port for replacing per-user library share records. */
interface LibraryAccessWriteRepository {
    suspend fun replaceUserLibraryAccess(
        serverId: String,
        records: List<UserLibraryAccessRecord>,
    ): Either<MiruError.PersistenceError, Unit>
}

/**
 * Narrow CQRS access-control port for per-user library share records and section-key resolution.
 */
interface LibraryAccessRepository :
    LibraryAccessReadRepository,
    LibraryAccessWriteRepository
