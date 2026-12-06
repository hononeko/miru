package app.hononeko.miru.service

import app.hononeko.miru.adapter.CredentialRevocationResult
import app.hononeko.miru.adapter.MediaServerExternalUrl
import app.hononeko.miru.adapter.MediaServerRegistry
import app.hononeko.miru.auth.CredentialCrypto
import app.hononeko.miru.auth.CredentialPurpose
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.AdminServerStatusDto
import app.hononeko.miru.http.DisconnectServerResponse
import app.hononeko.miru.http.RemoveServerResponse
import app.hononeko.miru.persistence.isUniqueConstraintViolation
import app.hononeko.miru.persistence.model.ExternalUrlUpdate
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.MediaServerSlug
import app.hononeko.miru.persistence.model.SlugUpdate
import app.hononeko.miru.persistence.repository.MediaServerRepository
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import org.slf4j.LoggerFactory

/**
 * Coordinates disconnecting UI-configured media servers (stopping monitoring, closing active
 * sessions into history, delegating credential revocation to the server's provider, and preserving
 * historical data) and permanently removing disconnected servers along with their cascaded data.
 */
class MediaServerManagementService(
    private val mediaServerRegistry: MediaServerRegistry,
    private val mediaServerRepository: MediaServerRepository,
    private val mediaServerStatusService: MediaServerStatusService =
        MediaServerStatusService(mediaServerRegistry, mediaServerRepository),
    private val encryptionKey: String? = null,
    private val onServerDisconnected: suspend (String) -> Unit = {},
    private val onServerRemoved: suspend (String) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val logger = LoggerFactory.getLogger(MediaServerManagementService::class.java)

    suspend fun disconnectServer(
        principal: MiruPrincipal,
        serverId: String,
    ): Either<MiruError, DisconnectServerResponse> =
        either {
            val trimmedId = validateServerId(serverId).bind()
            val record =
                mediaServerRepository.findById(trimmedId).bind()
                    ?: raise(MiruError.NotFound(resource = "Media server", id = trimmedId))

            val envKey = mediaServerRegistry.envKeyForRecord(record)
            ensure(envKey == null) {
                MiruError.Conflict(
                    "Server '${record.name}' is managed via environment variables${formatEnvKeyHint(envKey)} " +
                        "and cannot be disconnected from the Admin UI.",
                )
            }

            val runtimeActive = mediaServerRegistry.isRuntimeActiveForRecord(record)
            val hasStoredToken = !record.encryptedToken.isNullOrBlank()
            ensure(runtimeActive || hasStoredToken) {
                MiruError.Conflict("Server '${record.name}' is already disconnected.")
            }

            // Decrypt any stored secret before clearing DB storage so the provider can attempt revocation; never log or serialize it.
            val encryptedToken = record.encryptedToken
            val plainSecret =
                if (!encryptedToken.isNullOrBlank()) {
                    CredentialCrypto
                        .decrypt(
                            encrypted = encryptedToken,
                            encryptionKey = encryptionKey,
                            purpose = CredentialPurpose.MEDIA_SERVER_TOKEN,
                            recordId = record.machineId,
                        ).getOrNull()
                } else {
                    null
                }

            val closedSessions = mediaServerRegistry.disconnectServer(record.id).bind()

            mediaServerRepository.clearCredentials(record.id, clock()).bind()
            mediaServerRegistry.notifyServerStatusChanged()
            onServerDisconnected(record.id)

            val revocation =
                mediaServerRegistry.providerForType(record.serverType)?.revokeCredentials(record, plainSecret)
                    ?: CredentialRevocationResult(revoked = false, notice = null)

            logger.info(
                "Admin action=disconnect admin={} serverId={} serverName={} serverType={} closedSessions={} credentialRevoked={}",
                principal.username,
                record.id,
                record.name,
                record.serverType.lowercase(),
                closedSessions,
                revocation.revoked,
            )

            DisconnectServerResponse(
                serverId = record.id,
                serverName = record.name,
                serverType = record.serverType.lowercase(),
                disconnected = true,
                closedSessions = closedSessions,
                credentialRevoked = revocation.revoked,
                revocationNotice = revocation.notice,
            )
        }

    suspend fun removeServer(
        principal: MiruPrincipal,
        serverId: String,
    ): Either<MiruError, RemoveServerResponse> =
        either {
            val trimmedId = validateServerId(serverId).bind()
            val record =
                mediaServerRepository.findById(trimmedId).bind()
                    ?: raise(MiruError.NotFound(resource = "Media server", id = trimmedId))

            val envKey = mediaServerRegistry.envKeyForRecord(record)
            ensure(envKey == null) {
                MiruError.Conflict(
                    "Server '${record.name}' is managed via environment variables${formatEnvKeyHint(envKey)} and cannot be removed.",
                )
            }

            val runtimeActive = mediaServerRegistry.isRuntimeActiveForRecord(record)
            val hasStoredToken = !record.encryptedToken.isNullOrBlank()
            ensure(!runtimeActive && !hasStoredToken) {
                MiruError.Conflict("Disconnect server '${record.name}' before removing it and its data.")
            }

            val counts = mediaServerRepository.countServerData(record.id).bind()
            val deleted = mediaServerRepository.delete(record.id).bind()
            ensure(deleted) {
                MiruError.NotFound(resource = "Media server", id = trimmedId)
            }

            mediaServerRegistry.notifyServerStatusChanged()
            onServerRemoved(record.id)

            logger.info(
                "Admin action=remove admin={} serverId={} serverName={} serverType={} deletedPlays={} deletedUsers={} deletedLibraries={}",
                principal.username,
                record.id,
                record.name,
                record.serverType.lowercase(),
                counts.plays,
                counts.users,
                counts.libraries,
            )

            RemoveServerResponse(
                serverId = record.id,
                serverName = record.name,
                serverType = record.serverType.lowercase(),
                removed = true,
                deletedPlays = counts.plays,
                deletedUsers = counts.users,
                deletedLibraries = counts.libraries,
            )
        }

    suspend fun updateExternalUrl(
        principal: MiruPrincipal,
        serverId: String,
        externalUrl: String?,
    ): Either<MiruError, AdminServerStatusDto> =
        updateServer(
            principal = principal,
            serverId = serverId,
            externalUrl = ExternalUrlUpdate.Set(externalUrl),
            slug = SlugUpdate.Unchanged,
        )

    suspend fun updateServer(
        principal: MiruPrincipal,
        serverId: String,
        externalUrl: ExternalUrlUpdate = ExternalUrlUpdate.Unchanged,
        slug: SlugUpdate = SlugUpdate.Unchanged,
    ): Either<MiruError, AdminServerStatusDto> =
        either {
            val trimmedId = validateServerId(serverId).bind()
            val validatedExternalUrl =
                when (externalUrl) {
                    ExternalUrlUpdate.Unchanged -> ExternalUrlUpdate.Unchanged
                    is ExternalUrlUpdate.Set -> ExternalUrlUpdate.Set(MediaServerExternalUrl.validate(externalUrl.value).bind())
                }
            val validatedSlug =
                when (slug) {
                    SlugUpdate.Unchanged -> SlugUpdate.Unchanged
                    is SlugUpdate.Set -> SlugUpdate.Set(MediaServerSlug.validate(slug.value).bind())
                }

            val existing =
                mediaServerRepository.findById(trimmedId).bind()
                    ?: raise(MiruError.NotFound(resource = "Media server", id = trimmedId))

            val envKey = mediaServerRegistry.envKeyForRecord(existing)
            ensure(envKey == null) {
                MiruError.Conflict(
                    "Server '${existing.name}' is managed via environment variables${formatEnvKeyHint(envKey)} " +
                        "and cannot be modified from the Admin UI.",
                )
            }

            if (validatedSlug is SlugUpdate.Set) {
                val conflicting = mediaServerRepository.findBySlug(validatedSlug.value).bind()
                ensure(conflicting == null || conflicting.id == existing.id) {
                    MiruError.Conflict("Slug '${validatedSlug.value}' is already in use by another media server")
                }
            }

            if (validatedExternalUrl is ExternalUrlUpdate.Unchanged && validatedSlug is SlugUpdate.Unchanged) {
                return@either mediaServerStatusService.adminServerStatus(existing.id)
                    ?: raise(MiruError.NotFound(resource = "Media server", id = trimmedId))
            }

            val updated =
                mediaServerRepository
                    .updateSettings(
                        id = trimmedId,
                        externalUrl = validatedExternalUrl,
                        slug = validatedSlug,
                        updatedAtMs = clock(),
                    ).mapLeft { err ->
                        if (validatedSlug is SlugUpdate.Set && isUniqueConstraintViolation(err.cause)) {
                            MiruError.Conflict("Slug '${validatedSlug.value}' is already in use by another media server")
                        } else {
                            err
                        }
                    }.bind()
                    ?: raise(MiruError.NotFound(resource = "Media server", id = trimmedId))

            mediaServerRegistry.notifyServerStatusChanged()
            logServerUpdate(principal, existing.slug, updated, validatedExternalUrl, validatedSlug)

            mediaServerStatusService.adminServerStatus(updated.id)
                ?: raise(MiruError.NotFound(resource = "Media server", id = trimmedId))
        }

    private fun logServerUpdate(
        principal: MiruPrincipal,
        previousSlug: String,
        updated: MediaServerRecord,
        externalUrl: ExternalUrlUpdate,
        slug: SlugUpdate,
    ) {
        when {
            externalUrl is ExternalUrlUpdate.Set && slug is SlugUpdate.Unchanged ->
                logger.info(
                    "Admin action=update_external_url admin={} serverId={} serverName={} serverType={} externalUrl={}",
                    principal.username,
                    updated.id,
                    updated.name,
                    updated.serverType.lowercase(),
                    externalUrl.value ?: "<cleared>",
                )

            externalUrl is ExternalUrlUpdate.Unchanged && slug is SlugUpdate.Set ->
                logger.info(
                    "Admin action=update_slug admin={} serverId={} serverName={} serverType={} previousSlug={} slug={}",
                    principal.username,
                    updated.id,
                    updated.name,
                    updated.serverType.lowercase(),
                    previousSlug,
                    slug.value,
                )

            externalUrl is ExternalUrlUpdate.Set && slug is SlugUpdate.Set ->
                logger.info(
                    "Admin action=update_server admin={} serverId={} serverName={} serverType={} " +
                        "externalUrl={} previousSlug={} slug={}",
                    principal.username,
                    updated.id,
                    updated.name,
                    updated.serverType.lowercase(),
                    externalUrl.value ?: "<cleared>",
                    previousSlug,
                    slug.value,
                )

            else -> Unit
        }
    }

    private fun formatEnvKeyHint(envKey: String?): String =
        if (envKey == null || envKey == "ENV") "" else " (MEDIA_SERVER_${envKey}_*)"

    private fun validateServerId(serverId: String): Either<MiruError.ValidationError, String> =
        either {
            val trimmed = serverId.trim()
            ensure(trimmed.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "Server ID must not be empty",
                    fieldErrors = mapOf("id" to "must not be empty"),
                )
            }
            trimmed
        }
}
