package app.hononeko.miru.service

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.repository.MediaServerRepository
import arrow.core.Either

/**
 * Resolves a user-supplied server reference (either an immutable server UUID or a persistent
 * human-readable `slug`) to its canonical server UUID via [MediaServerRepository.findByIdOrSlug].
 *
 * - Returns `null` when [serverRef] is `null` or blank.
 * - Returns the matched server's canonical `id` when found.
 * - Passes unknown references through unchanged (trimmed) so callers preserve existing
 *   backward-compatible empty-result vs `404 Not Found` semantics.
 */
suspend fun MediaServerRepository?.resolveOptionalServerId(
    serverRef: String?,
): Either<MiruError.PersistenceError, String?> {
    val trimmed = serverRef?.trim()?.takeIf { it.isNotEmpty() } ?: return Either.Right(null)
    val repo = this ?: return Either.Right(trimmed)
    return repo.findByIdOrSlug(trimmed).map { server -> server?.id ?: trimmed }
}
