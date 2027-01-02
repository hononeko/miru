package app.hononeko.miru.service

import app.hononeko.miru.adapter.CredentialRevocationResult
import app.hononeko.miru.adapter.MediaServerExternalUrl
import app.hononeko.miru.adapter.MediaServerProviderCatalog
import app.hononeko.miru.adapter.ServerCredentials
import app.hononeko.miru.adapter.ServerCredentialsCodec
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.auth.CredentialCrypto
import app.hononeko.miru.auth.CredentialPurpose
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.AllowSelfLinkingUpdate
import app.hononeko.miru.persistence.port.isUniqueConstraintError
import app.hononeko.miru.persistence.model.ExternalUrlUpdate
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.MediaServerSlug
import app.hononeko.miru.persistence.model.NameUpdate
import app.hononeko.miru.persistence.model.SlugUpdate
import app.hononeko.miru.persistence.repository.MediaServerRepository
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import org.slf4j.LoggerFactory

private const val MAX_SERVER_NAME_LENGTH = 128
private const val ASCII_SPACE = 0x20
private const val ASCII_DEL = 0x7F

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
    private val onBeforeServerDisconnected: suspend (serverType: String, serverId: String) -> Unit = { _, _ -> },
    private val onServerDisconnected: suspend (String) -> Unit = {},
    private val onServerRemoved: suspend (String) -> Unit = {},
    private val onServerRemovedWithType: suspend (serverType: String, serverId: String) -> Unit = { _, _ -> },
    private val onExternalUrlCleared: suspend (String) -> Unit = {},
    private val selfLinkCapabilityChecker: suspend (MediaServerRecord) -> String? = { null },
    private val onSelfLinkingDisabled: suspend (String) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val logger = LoggerFactory.getLogger(MediaServerManagementService::class.java)

    suspend fun disconnectServer(
        principal: MiruPrincipal,
        serverId: String,
    ): Either<MiruError, DisconnectServerResult> =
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
            val decryptedCredentials =
                if (!encryptedToken.isNullOrBlank()) {
                    CredentialCrypto
                        .decrypt(
                            encrypted = encryptedToken,
                            encryptionKey = encryptionKey,
                            purpose = CredentialPurpose.MEDIA_SERVER_TOKEN,
                            recordId = record.machineId,
                        ).getOrNull()
                        ?.let { decrypted ->
                            ServerCredentialsCodec.decode(decrypted).getOrNull()
                                ?: decrypted.trim().takeIf { it.isNotEmpty() }?.let(ServerCredentials::Token)
                        }
                } else {
                    null
                }

            onBeforeServerDisconnected(record.serverType.lowercase(), record.id)
            val closedSessions = mediaServerRegistry.disconnectServer(record.id).bind()

            mediaServerRepository.clearCredentials(record.id, clock()).map {}.bind()
            mediaServerRegistry.notifyServerStatusChanged()
            onServerDisconnected(record.id)

            val provider = mediaServerRegistry.providerForType(record.serverType)
            val revocation =
                if (provider != null) {
                    provider.revokeStoredCredentials(record, decryptedCredentials)
                } else if (decryptedCredentials != null) {
                    CredentialRevocationResult(
                        revoked = false,
                        notice =
                            "Credentials were removed from Miru, but automatic upstream revocation could not run " +
                                "because '${record.serverType.lowercase()}' is currently disabled by server configuration. " +
                                "Revoke the API key or credentials manually on '${record.name}' if needed.",
                    )
                } else {
                    CredentialRevocationResult(revoked = false, notice = null)
                }

            logger.info(
                "Admin action=disconnect admin={} serverId={} serverName={} serverType={} closedSessions={} credentialRevoked={}",
                principal.username,
                record.id,
                record.name,
                record.serverType.lowercase(),
                closedSessions,
                revocation.revoked,
            )

            DisconnectServerResult(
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
    ): Either<MiruError, RemoveServerResult> =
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
            onServerRemovedWithType(record.serverType.lowercase(), record.id)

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

            RemoveServerResult(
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
    ): Either<MiruError, AdminServerStatus> =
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
        name: NameUpdate = NameUpdate.Unchanged,
        allowSelfLinking: AllowSelfLinkingUpdate = AllowSelfLinkingUpdate.Unchanged,
    ): Either<MiruError, AdminServerStatus> =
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
            val validatedName =
                when (name) {
                    NameUpdate.Unchanged -> NameUpdate.Unchanged
                    is NameUpdate.Set -> NameUpdate.Set(validateServerName(name.value).bind())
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

            if (allowSelfLinking is AllowSelfLinkingUpdate.Set && allowSelfLinking.value) {
                val normalizedType = existing.serverType.lowercase()
                ensure(MediaServerProviderCatalog.supportsSelfLinking(existing.serverType)) {
                    MiruError.ValidationError(
                        message = "Self-service account linking is not supported for server type '$normalizedType'",
                        fieldErrors = mapOf("allowSelfLinking" to "not supported for server type '$normalizedType'"),
                    )
                }
            }

            if (validatedSlug is SlugUpdate.Set) {
                val conflicting = mediaServerRepository.findBySlug(validatedSlug.value).bind()
                ensure(conflicting == null || conflicting.id == existing.id) {
                    MiruError.Conflict("Slug '${validatedSlug.value}' is already in use by another media server")
                }
            }

            if (hasNoServerSettingsChanges(validatedExternalUrl, validatedSlug, validatedName, allowSelfLinking)) {
                return@either mediaServerStatusService.adminServerStatus(existing.id)
                    ?: raise(MiruError.NotFound(resource = "Media server", id = trimmedId))
            }

            val updated =
                mediaServerRepository
                    .updateSettings(
                        id = trimmedId,
                        externalUrl = validatedExternalUrl,
                        slug = validatedSlug,
                        name = validatedName,
                        allowSelfLinking = allowSelfLinking,
                        updatedAtMs = clock(),
                    ).mapLeft { err ->
                        if (validatedSlug is SlugUpdate.Set && isUniqueConstraintError(err)) {
                            MiruError.Conflict("Slug '${validatedSlug.value}' is already in use by another media server")
                        } else {
                            err
                        }
                    }.bind()
                    ?: raise(MiruError.NotFound(resource = "Media server", id = trimmedId))

            if (validatedExternalUrl is ExternalUrlUpdate.Set &&
                validatedExternalUrl.value == null &&
                existing.externalUrl != null
            ) {
                onExternalUrlCleared(updated.id)
            }
            if (existing.allowSelfLinking && allowSelfLinking is AllowSelfLinkingUpdate.Set && !allowSelfLinking.value) {
                onSelfLinkingDisabled(updated.id)
            }

            mediaServerRegistry.notifyServerStatusChanged()
            logServerUpdate(principal, existing, updated, validatedExternalUrl, validatedSlug, validatedName, allowSelfLinking)

            val selfLinkingWarning =
                if (allowSelfLinking is AllowSelfLinkingUpdate.Set && allowSelfLinking.value && !existing.allowSelfLinking) {
                    selfLinkCapabilityChecker(updated)
                } else {
                    null
                }

            val status =
                mediaServerStatusService.adminServerStatus(updated.id)
                    ?: raise(MiruError.NotFound(resource = "Media server", id = trimmedId))
            if (selfLinkingWarning != null) {
                status.copy(selfLinkingWarning = selfLinkingWarning)
            } else {
                status
            }
        }

    private fun hasNoServerSettingsChanges(
        externalUrl: ExternalUrlUpdate,
        slug: SlugUpdate,
        name: NameUpdate,
        allowSelfLinking: AllowSelfLinkingUpdate,
    ): Boolean =
        listOf(
            externalUrl is ExternalUrlUpdate.Unchanged,
            slug is SlugUpdate.Unchanged,
            name is NameUpdate.Unchanged,
            allowSelfLinking is AllowSelfLinkingUpdate.Unchanged,
        ).all { it }

    private fun logServerUpdate(
        principal: MiruPrincipal,
        previous: MediaServerRecord,
        updated: MediaServerRecord,
        externalUrl: ExternalUrlUpdate,
        slug: SlugUpdate,
        name: NameUpdate,
        allowSelfLinking: AllowSelfLinkingUpdate,
    ) {
        val urlSet = externalUrl is ExternalUrlUpdate.Set
        val slugSet = slug is SlugUpdate.Set
        val nameSet = name is NameUpdate.Set
        val selfLinkingSet = allowSelfLinking is AllowSelfLinkingUpdate.Set
        when {
            urlSet && !slugSet && !nameSet && !selfLinkingSet ->
                logger.info(
                    "Admin action=update_external_url admin={} serverId={} serverName={} serverType={} externalUrl={}",
                    principal.username,
                    updated.id,
                    updated.name,
                    updated.serverType.lowercase(),
                    externalUrl.value ?: "<cleared>",
                )

            !urlSet && slugSet && !nameSet && !selfLinkingSet ->
                logger.info(
                    "Admin action=update_slug admin={} serverId={} serverName={} serverType={} previousSlug={} slug={}",
                    principal.username,
                    updated.id,
                    updated.name,
                    updated.serverType.lowercase(),
                    previous.slug,
                    slug.value,
                )

            !urlSet && !slugSet && nameSet && !selfLinkingSet ->
                logger.info(
                    "Admin action=update_name admin={} serverId={} previousName={} serverName={} serverType={}",
                    principal.username,
                    updated.id,
                    previous.name,
                    updated.name,
                    updated.serverType.lowercase(),
                )

            urlSet || slugSet || nameSet || selfLinkingSet ->
                logger.info(
                    "Admin action=update_server admin={} serverId={} previousName={} serverName={} serverType={} " +
                        "externalUrl={} previousSlug={} slug={} allowSelfLinking={}",
                    principal.username,
                    updated.id,
                    previous.name,
                    updated.name,
                    updated.serverType.lowercase(),
                    if (externalUrl is ExternalUrlUpdate.Set) externalUrl.value ?: "<cleared>" else "<unchanged>",
                    previous.slug,
                    if (slug is SlugUpdate.Set) slug.value else "<unchanged>",
                    if (allowSelfLinking is AllowSelfLinkingUpdate.Set) allowSelfLinking.value else "<unchanged>",
                )

            else -> Unit
        }
    }

    private fun validateServerName(rawName: String): Either<MiruError.ValidationError, String> =
        either {
            val trimmed = rawName.trim()
            ensure(trimmed.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "Invalid server name: must not be empty",
                    fieldErrors = mapOf("name" to "must not be empty"),
                )
            }
            ensure(trimmed.length <= MAX_SERVER_NAME_LENGTH && !hasControlChars(rawName)) {
                MiruError.ValidationError(
                    message = "Invalid server name: must be 1..$MAX_SERVER_NAME_LENGTH characters without control characters",
                    fieldErrors = mapOf("name" to "must be 1..$MAX_SERVER_NAME_LENGTH characters without control characters"),
                )
            }
            trimmed
        }

    private fun hasControlChars(value: String): Boolean =
        value.any { ch -> ch.code < ASCII_SPACE || ch.code == ASCII_DEL }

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
